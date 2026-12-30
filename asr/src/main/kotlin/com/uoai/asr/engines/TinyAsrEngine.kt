package com.uoai.asr.engines

import com.uoai.asr.AsrEngine
import com.uoai.asr.AsrModelNotReadyException
import com.uoai.asr.AsrModelState
import com.uoai.asr.AsrModelStatus
import com.uoai.asr.AsrProfile
import com.uoai.asr.AsrQueueSnapshot
import com.uoai.asr.AsrRequest
import com.uoai.asr.AsrRequestCancelledException
import com.uoai.asr.AsrRequestRecord
import com.uoai.asr.AsrRequestStatus
import com.uoai.asr.AsrResult
import com.uoai.asr.AsrStreamEvent
import com.uoai.asr.audio.DecodedAudio
import com.uoai.asr.audio.LiveAudioChunker
import com.uoai.asr.audio.WavPcmDecoder
import com.uoai.asr.runtime.AsrSegment
import com.uoai.asr.runtime.TinyAsrBackend
import com.uoai.asr.runtime.TinyAsrFullResult
import com.uoai.asr.runtime.TinyAsrJsonParser
import com.uoai.asr.runtime.TinyAsrWord
import com.uoai.core.resources.ComputeResourceCoordinator
import com.uoai.core.resources.DeviceResourceMonitor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

sealed interface TinyAsrStreamEvent {
    data class Started(val requestId: String, val packId: String, val language: String) : TinyAsrStreamEvent
    data class Partial(
        val requestId: String,
        val committedText: String,
        val partialText: String,
        val combinedText: String,
        val language: String,
        val languageConfidence: Float,
    ) : TinyAsrStreamEvent

    data class Committed(
        val requestId: String,
        val text: String,
        val words: List<TinyAsrWord>,
        val language: String,
        val eouProbability: Float? = null,
    ) : TinyAsrStreamEvent

    data class Completed(
        val requestId: String,
        val packId: String,
        val result: TinyAsrFullResult,
        val durationSec: Double,
        val elapsedMs: Long,
    ) : TinyAsrStreamEvent
}

/**
 * Decoupled Telegram TinyASR engine implementing the provider's [AsrEngine] interface.
 *
 * - **Pass 1 (Streaming):** Feeds 16 kHz mono float PCM in 320 ms windows through Silero VAD +
 *   greedy streaming decode (`nativeFeedPcm`), emitting partial & committed tokens immediately.
 * - **Pass 2 (Full-Context):** Runs beam-4 decoding + `tinypar` (`nativeTranscribeFile`) returning
 *   punctuated text, paragraph boundaries, and word-level timestamps.
 * - **Language Detection:** Passes explicit single language codes straight to TinyASR (bypassing
 *   `tinylid`); falls back to `tinylid_detect` only when `language` is `null`, empty, or `"auto"`.
 * - **Memory Lifecycle:**
 *   - `>= 8 GB` RAM devices: keeps the native handle resident.
 *   - `<= 4 GB` RAM devices: auto-unloads after 60 s of inactivity AND unloads immediately when
 *     a heavy Text LLM request starts.
 */
class TinyAsrEngine(
    val modelManager: TinyAsrModelManager,
    private val backend: TinyAsrBackend,
    private val scope: CoroutineScope,
    private val resourceCoordinator: ComputeResourceCoordinator? = null,
    private val deviceMonitor: DeviceResourceMonitor? = null,
    private val idleUnloadTimeoutMs: Long = DEFAULT_IDLE_UNLOAD_TIMEOUT_MS,
    private val beamWidth: Int = DEFAULT_BEAM_WIDTH,
    private val streamChunkSamples: Int = DEFAULT_STREAM_CHUNK_SAMPLES,
    private val clock: () -> Long = System::currentTimeMillis,
) : AsrEngine {

    private val executionMutex = Mutex()
    private val activeRequests = ConcurrentHashMap<String, AtomicBoolean>()
    private val activeCount = AtomicInteger(0)
    private var idleTimerJob: Job? = null

    private val _modelStatus = MutableStateFlow(mapStatus(modelManager.status.value))
    private val _queueState = MutableStateFlow(AsrQueueSnapshot())

    override val modelStatus: StateFlow<AsrModelStatus> = _modelStatus.asStateFlow()
    override val queueState: StateFlow<AsrQueueSnapshot> = _queueState.asStateFlow()

    init {
        backend.setMaxCachedModels(if (isHighRamDevice()) MAX_CACHED_PACKS_HIGH_RAM else 1)
        scope.launch {
            modelManager.status.collect { st ->
                _modelStatus.value = mapStatus(st)
            }
        }
        resourceCoordinator?.registerTrimListener {
            scope.launch {
                if (activeCount.get() == 0) {
                    modelManager.unloadIfIdle(releaseLidToo = true)
                }
            }
        }
        resourceCoordinator?.registerLlmStartListener {
            if (isLowRamDevice()) {
                scope.launch {
                    if (activeCount.get() == 0) {
                        cancelIdleTimer()
                        modelManager.unloadIfIdle(releaseLidToo = true)
                    }
                }
            }
        }
    }

    /** Returns `true` on `<= 4 GB` RAM devices where TinyASR must auto-unload aggressively. */
    fun isLowRamDevice(): Boolean {
        val totalMb = deviceTotalRamMb()
        return totalMb in 1L..LOW_RAM_THRESHOLD_MB
    }

    /** Returns `true` on `>= 8 GB` RAM devices where TinyASR stays resident in memory. */
    fun isHighRamDevice(): Boolean = deviceTotalRamMb() >= HIGH_RAM_THRESHOLD_MB

    fun deviceTotalRamMb(): Long {
        val fromMonitor = deviceMonitor?.memoryInfo()?.totalMb ?: 0L
        if (fromMonitor > 0L) return fromMonitor
        return resourceCoordinator?.snapshot?.value?.deviceTotalMb ?: 0L
    }

    /** Pass 1 streaming flow emitting live partial tokens, commits, and final Pass-2/tinypar result. */
    fun streamPass1(
        pcm: FloatArray,
        sampleRate: Int = DecodedAudio.TARGET_SAMPLE_RATE,
        language: String? = null,
        packId: String? = null,
        requestId: String = "tinyasr-" + UUID.randomUUID(),
        clientId: String = "internal",
    ): Flow<TinyAsrStreamEvent> = flow {
        val cancelFlag = AtomicBoolean(false)
        activeRequests[requestId] = cancelFlag
        activeCount.incrementAndGet()
        cancelIdleTimer()

        val createdAt = clock()
        val pcm16k = ensure16kMonoFloat(pcm, sampleRate)
        val durSec = pcm16k.size.toDouble() / DecodedAudio.TARGET_SAMPLE_RATE
        val explicitLang = normalizeLanguageParam(language)
        if (!modelManager.status.value.hasAnyInstalled()) {
            throw AsrModelNotReadyException(
                "No TinyASR language pack is installed (with Silero VAD, TinyLID & TinyPar). Download a pack in Models -> ASR.",
            )
        }

        val startMs = clock()
        var resolvedPackId = packId ?: modelManager.status.value.loadedPackId ?: TinyAsrModelCatalog.DEFAULT_PACK.id
        var outcome = AsrRequestStatus.COMPLETED
        var errMsg: String? = null

        try {
            executionMutex.withLock {
                val (resolvedPack, effectiveLang) = resolvePackAndLanguage(pcm16k, packId, explicitLang)
                    ?: throw AsrModelNotReadyException(
                        "No TinyASR language pack is installed (with Silero VAD, TinyLID & TinyPar). Download a pack in Models -> ASR.",
                    )
                resolvedPackId = resolvedPack.id
                recordStatus(requestId, clientId, resolvedPack.id, AsrRequestStatus.RUNNING, createdAt, durSec, pcm16k.size * 4L, language)

                backend.setMaxCachedModels(if (isHighRamDevice()) MAX_CACHED_PACKS_HIGH_RAM else 1)
                modelManager.ensureLoaded(resolvedPack.id)
                backend.configureSession(language = effectiveLang, beamWidth = beamWidth)

                emit(TinyAsrStreamEvent.Started(requestId, resolvedPack.id, effectiveLang ?: "auto"))

                val committedWords = mutableListOf<com.uoai.asr.runtime.TinyAsrWord>()
                var resolvedLang = effectiveLang ?: "auto"
                var resolvedConf = if (effectiveLang != null) 1.0f else 0f

                val step = streamChunkSamples.coerceAtLeast(1600)
                var offset = 0
                while (offset < pcm16k.size) {
                    if (cancelFlag.get()) {
                        throw AsrRequestCancelledException(requestId)
                    }
                    val end = (offset + step).coerceAtMost(pcm16k.size)
                    val chunk = if (offset == 0 && end == pcm16k.size) pcm16k else pcm16k.copyOfRange(offset, end)
                    val update = backend.feedPcm(chunk)

                    if (update.language.isNotBlank() && update.language != "auto") {
                        resolvedLang = update.language
                        resolvedConf = update.languageConfidence
                    }
                    if (update.replacedWords != null) {
                        committedWords.clear()
                        committedWords.addAll(update.replacedWords)
                    } else if (update.committedWords.isNotEmpty()) {
                        committedWords.addAll(update.committedWords)
                        emit(
                            TinyAsrStreamEvent.Committed(
                                requestId = requestId,
                                text = TinyAsrJsonParser.joinWords(update.committedWords),
                                words = update.committedWords,
                                language = resolvedLang,
                                eouProbability = update.eouProbability,
                            ),
                        )
                    }

                    if (update.hasPartialEvent) {
                        val committedStr = TinyAsrJsonParser.joinWords(committedWords)
                        val partialStr = TinyAsrJsonParser.joinWords(update.openWords + update.tailWords)
                        val combined = listOf(committedStr, partialStr).filter { it.isNotBlank() }.joinToString(" ")
                        emit(
                            TinyAsrStreamEvent.Partial(
                                requestId = requestId,
                                committedText = committedStr,
                                partialText = partialStr,
                                combinedText = combined,
                                language = resolvedLang,
                                languageConfidence = resolvedConf,
                            ),
                        )
                    }
                    offset = end
                }

                if (cancelFlag.get()) {
                    throw AsrRequestCancelledException(requestId)
                }

                val fin = backend.finalizeSession()
                if (fin.language.isNotBlank() && fin.language != "auto") {
                    resolvedLang = fin.language
                    resolvedConf = fin.languageConfidence
                }
                val finalWords = when {
                    fin.replacedWords != null -> fin.replacedWords
                    fin.committedWords.isNotEmpty() -> {
                        committedWords.addAll(fin.committedWords)
                        committedWords.toList()
                    }
                    else -> committedWords.toList()
                }
                val (fullText, paragraphs) = TinyAsrJsonParser.assembleParagraphs(finalWords)
                val fullResult = TinyAsrFullResult(
                    text = fullText,
                    paragraphs = paragraphs,
                    words = finalWords.filter { it.text != "\n" && it.text != "\n\n" },
                    language = resolvedLang,
                    languageConfidence = resolvedConf,
                )
                val elapsed = (clock() - startMs).coerceAtLeast(1L)
                emit(TinyAsrStreamEvent.Completed(requestId, resolvedPackId, fullResult, durSec, elapsed))
            }
        } catch (e: CancellationException) {
            outcome = AsrRequestStatus.CANCELLED
            throw e
        } catch (e: AsrRequestCancelledException) {
            outcome = AsrRequestStatus.CANCELLED
            throw e
        } catch (e: Throwable) {
            outcome = AsrRequestStatus.FAILED
            errMsg = e.message ?: e::class.simpleName
            throw e
        } finally {
            activeRequests.remove(requestId)
            val remaining = activeCount.decrementAndGet().coerceAtLeast(0)
            recordStatus(requestId, clientId, resolvedPackId, outcome, createdAt, durSec, pcm16k.size * 4L, language, errMsg)
            if (remaining == 0) {
                scheduleIdleUnloadIfNeeded()
            }
        }
    }

    /**
     * Pass 2 full-context transcription (Silero VAD -> beam search width 4 -> `tinypar`).
     * Automatically resamples non-16 kHz audio (44.1 kHz / 48 kHz) to 16 kHz mono float32.
     */
    suspend fun transcribeFullContext(
        pcm: FloatArray,
        sampleRate: Int = DecodedAudio.TARGET_SAMPLE_RATE,
        language: String? = null,
        packId: String? = null,
        requestId: String = "tinyasr-" + UUID.randomUUID(),
        clientId: String = "internal",
    ): Pair<TinyAsrFullResult, Pair<String, Long>> {
        val cancelFlag = AtomicBoolean(false)
        activeRequests[requestId] = cancelFlag
        activeCount.incrementAndGet()
        cancelIdleTimer()

        val createdAt = clock()
        val pcm16k = ensure16kMonoFloat(pcm, sampleRate)
        val durSec = pcm16k.size.toDouble() / DecodedAudio.TARGET_SAMPLE_RATE
        val explicitLang = normalizeLanguageParam(language)
        if (!modelManager.status.value.hasAnyInstalled()) {
            throw AsrModelNotReadyException(
                "No TinyASR language pack is installed (with Silero VAD, TinyLID & TinyPar). Download a pack in Models -> ASR.",
            )
        }

        var resolvedPackId = packId ?: modelManager.status.value.loadedPackId ?: TinyAsrModelCatalog.DEFAULT_PACK.id
        var outcome = AsrRequestStatus.COMPLETED
        var errMsg: String? = null
        val startMs = clock()
        try {
            return executionMutex.withLock {
                if (cancelFlag.get()) throw AsrRequestCancelledException(requestId)
                backend.setMaxCachedModels(if (isHighRamDevice()) MAX_CACHED_PACKS_HIGH_RAM else 1)

                val multiPackAuto = explicitLang == null && packId == null && installedPackCount() > 1
                if (multiPackAuto && durSec > MULTI_PACK_CHUNK_THRESHOLD_SEC) {
                    val chunks = LiveAudioChunker.splitDecodedAudio(
                        decoded = DecodedAudio(pcm16k, DecodedAudio.TARGET_SAMPLE_RATE, durSec),
                        maxChunkSec = 20,
                        minChunkSec = 3,
                    )
                    if (chunks.size > 1) {
                        val combinedWords = mutableListOf<TinyAsrWord>()
                        val combinedParagraphs = mutableListOf<String>()
                        val combinedText = StringBuilder()
                        var firstLang = "auto"
                        var firstConf = 0f
                        var lastPackId = resolvedPackId
                        for ((idx, chunk) in chunks.withIndex()) {
                            if (cancelFlag.get()) throw AsrRequestCancelledException(requestId)
                            val (pack, detLang) = resolvePackAndLanguage(chunk.samples, null, null)
                                ?: throw AsrModelNotReadyException("No TinyASR language pack is installed.")
                            lastPackId = pack.id
                            modelManager.ensureLoaded(pack.id)
                            val res = backend.transcribeFile(
                                pcm16kMono = chunk.samples,
                                language = detLang,
                                beamWidth = beamWidth,
                            )
                            if (idx == 0) {
                                firstLang = res.language
                                firstConf = res.languageConfidence
                            }
                            if (res.text.isNotBlank()) {
                                if (combinedText.isNotEmpty()) combinedText.append("\n\n")
                                combinedText.append(res.text)
                            }
                            combinedParagraphs.addAll(res.paragraphs)
                            val offsetSec = chunk.startSample.toDouble() / DecodedAudio.TARGET_SAMPLE_RATE
                            combinedWords.addAll(
                                res.words.map { w ->
                                    w.copy(startSec = w.startSec + offsetSec, endSec = w.endSec + offsetSec)
                                },
                            )
                        }
                        resolvedPackId = lastPackId
                        recordStatus(requestId, clientId, resolvedPackId, AsrRequestStatus.RUNNING, createdAt, durSec, pcm16k.size * 4L, language)
                        val elapsed = (clock() - startMs).coerceAtLeast(1L)
                        return@withLock TinyAsrFullResult(
                            text = combinedText.toString(),
                            paragraphs = combinedParagraphs,
                            words = combinedWords,
                            language = firstLang,
                            languageConfidence = firstConf,
                        ) to (resolvedPackId to elapsed)
                    }
                }

                val (resolvedPack, effectiveLang) = resolvePackAndLanguage(pcm16k, packId, explicitLang)
                    ?: throw AsrModelNotReadyException(
                        "No TinyASR language pack is installed (with Silero VAD, TinyLID & TinyPar). Download a pack in Models -> ASR.",
                    )
                resolvedPackId = resolvedPack.id
                recordStatus(requestId, clientId, resolvedPack.id, AsrRequestStatus.RUNNING, createdAt, durSec, pcm16k.size * 4L, language)
                modelManager.ensureLoaded(resolvedPack.id)
                val result = backend.transcribeFile(
                    pcm16kMono = pcm16k,
                    language = effectiveLang,
                    beamWidth = beamWidth,
                )
                val elapsed = (clock() - startMs).coerceAtLeast(1L)
                result to (resolvedPack.id to elapsed)
            }
        } catch (e: CancellationException) {
            outcome = AsrRequestStatus.CANCELLED
            throw e
        } catch (e: AsrRequestCancelledException) {
            outcome = AsrRequestStatus.CANCELLED
            throw e
        } catch (e: Throwable) {
            outcome = AsrRequestStatus.FAILED
            errMsg = e.message ?: e::class.simpleName
            throw e
        } finally {
            activeRequests.remove(requestId)
            val remaining = activeCount.decrementAndGet().coerceAtLeast(0)
            recordStatus(requestId, clientId, resolvedPackId, outcome, createdAt, durSec, pcm16k.size * 4L, language, errMsg)
            if (remaining == 0) {
                scheduleIdleUnloadIfNeeded()
            }
        }
    }

    override fun stream(request: AsrRequest): Flow<AsrStreamEvent> = flow {
        val packId = TinyAsrModelCatalog.resolvePackOrNull(request.requestedModel)?.id
        streamPass1(
            pcm = request.audio.samples,
            sampleRate = request.audio.sampleRate,
            language = request.language,
            packId = packId,
            requestId = request.requestId,
            clientId = request.clientId,
        ).collect { ev ->
            when (ev) {
                is TinyAsrStreamEvent.Started ->
                    emit(AsrStreamEvent.Started(ev.requestId, "tinyasr-${ev.packId}", ev.language))
                is TinyAsrStreamEvent.Partial ->
                    if (ev.partialText.isNotBlank()) {
                        emit(
                            AsrStreamEvent.Segment(
                                ev.requestId,
                                AsrSegment(id = 0, startSec = 0.0, endSec = request.audio.durationSec, text = ev.partialText),
                                ev.language,
                            ),
                        )
                    }
                is TinyAsrStreamEvent.Committed ->
                    emit(
                        AsrStreamEvent.Segment(
                            ev.requestId,
                            AsrSegment(
                                id = 0,
                                startSec = ev.words.firstOrNull()?.startSec ?: 0.0,
                                endSec = ev.words.lastOrNull()?.endSec ?: request.audio.durationSec,
                                text = ev.text,
                            ),
                            ev.language,
                        ),
                    )
                is TinyAsrStreamEvent.Completed -> {
                    val segs = buildSegmentsFromWords(ev.result.words, ev.result.text, ev.durationSec)
                    emit(
                        AsrStreamEvent.Completed(
                            AsrResult(
                                requestId = ev.requestId,
                                modelId = "tinyasr-${ev.packId}",
                                profile = AsrProfile.FAST,
                                text = ev.result.text,
                                language = ev.result.language,
                                durationSec = ev.durationSec,
                                segments = segs,
                                elapsedMs = ev.elapsedMs,
                                languageConfidence = ev.result.languageConfidence,
                            ),
                        ),
                    )
                }
            }
        }
    }

    override suspend fun transcribe(request: AsrRequest): AsrResult {
        val packId = TinyAsrModelCatalog.resolvePackOrNull(request.requestedModel)?.id
        val (full, meta) = transcribeFullContext(
            pcm = request.audio.samples,
            sampleRate = request.audio.sampleRate,
            language = request.language,
            packId = packId,
            requestId = request.requestId,
            clientId = request.clientId,
        )
        val (resolvedPackId, elapsedMs) = meta
        val segs = buildSegmentsFromWords(full.words, full.text, request.audio.durationSec)
        return AsrResult(
            requestId = request.requestId,
            modelId = "tinyasr-$resolvedPackId",
            profile = AsrProfile.FAST,
            text = full.text,
            language = full.language,
            durationSec = request.audio.durationSec,
            segments = segs,
            elapsedMs = elapsedMs,
            languageConfidence = full.languageConfidence,
        )
    }

    override fun cancel(requestId: String): Boolean {
        val flag = activeRequests[requestId] ?: return false
        flag.set(true)
        return true
    }

    override fun cancelAllForClient(clientId: String): Int = 0

    private fun installedPackCount(): Int =
        modelManager.status.value.installedPacks.keys.count { modelManager.isInstalled(it) }

    /**
     * Resolves which installed pack and single language code to use:
     * - Explicit `language` bypasses `tinylid` completely and selects the owning installed pack.
     * - `null`/`"auto"` across multiple installed packs runs standalone `tinylid` over the union
     *   of all installed packs' languages and routes directly to the winning pack.
     */
    suspend fun resolvePackAndLanguage(
        pcm16k: FloatArray,
        requestedPackId: String?,
        explicitLang: String?,
    ): Pair<TinyAsrLanguagePack, String?>? {
        if (explicitLang != null) {
            val pack = if (!requestedPackId.isNullOrBlank()) {
                TinyAsrModelCatalog.resolvePackOrNull(requestedPackId)?.takeIf {
                    modelManager.isInstalled(it.id) && it.languages.any { code -> code.equals(explicitLang, ignoreCase = true) }
                } ?: selectPack(requestedPackId, explicitLang)
            } else {
                selectPack(null, explicitLang)
            } ?: return null
            return pack to explicitLang
        }

        if (requestedPackId.isNullOrBlank() && installedPackCount() > 1 && pcm16k.isNotEmpty()) {
            val detected = modelManager.detectLanguageAcrossInstalledPacks(pcm16k)
            if (detected != null) {
                val (detLang, _) = detected
                val owningPack = modelManager.findInstalledPackForLanguage(detLang)
                if (owningPack != null) {
                    return owningPack to detLang
                }
            }
        }

        val fallback = selectPack(requestedPackId, null) ?: return null
        return fallback to null
    }

    fun selectPack(requestedPackId: String?, language: String?): TinyAsrLanguagePack? {
        if (!requestedPackId.isNullOrBlank()) {
            val explicit = TinyAsrModelCatalog.resolvePackOrNull(requestedPackId)
            if (explicit != null && modelManager.isInstalled(explicit.id)) return explicit
        }
        val langMatch = modelManager.findInstalledPackForLanguage(language)
        if (langMatch != null) return langMatch
        val loaded = modelManager.status.value.loadedPackId
        if (loaded != null && modelManager.isInstalled(loaded)) {
            return TinyAsrModelCatalog.resolvePackOrNull(loaded)
        }
        return modelManager.status.value.installedPacks.keys
            .firstNotNullOfOrNull { id ->
                TinyAsrModelCatalog.resolvePackOrNull(id)?.takeIf { modelManager.isInstalled(it.id) }
            }
    }

    /**
     * Explicit language bypasses `tinylid`; `null`, empty, `"auto"`, or comma-lists fall back to
     * `tinylid_detect` (`null` passed to JNI).
     */
    internal fun normalizeLanguageParam(raw: String?): String? {
        val clean = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        if (clean == "auto" || clean.contains(',')) return null
        return clean
    }

    /** Ensures audio is 16 kHz mono float32 PCM, resampling 44.1 kHz / 48 kHz etc. cleanly. */
    fun ensure16kMonoFloat(samples: FloatArray, sampleRate: Int): FloatArray {
        if (samples.isEmpty() || sampleRate == DecodedAudio.TARGET_SAMPLE_RATE || sampleRate <= 0) {
            return samples
        }
        return WavPcmDecoder.resampleLinear(samples, sampleRate, DecodedAudio.TARGET_SAMPLE_RATE)
    }

    private fun scheduleIdleUnloadIfNeeded() {
        cancelIdleTimer()
        if (!isLowRamDevice()) return
        idleTimerJob = scope.launch {
            delay(idleUnloadTimeoutMs)
            if (activeCount.get() == 0) {
                modelManager.unloadIfIdle()
            }
        }
    }

    private fun cancelIdleTimer() {
        idleTimerJob?.cancel()
        idleTimerJob = null
    }

    private fun mapStatus(st: TinyAsrModelsStatus): AsrModelStatus {
        val state = when {
            st.downloadingPackId != null -> AsrModelState.DOWNLOADING
            st.verifyingPackId != null -> AsrModelState.VERIFYING
            st.loadingPackId != null -> AsrModelState.LOADING
            st.loadedPackId != null && activeCount.get() > 0 -> AsrModelState.TRANSCRIBING
            st.loadedPackId != null -> AsrModelState.READY
            st.hasAnyInstalled() -> AsrModelState.INSTALLED
            st.errorMessage != null -> AsrModelState.ERROR
            else -> AsrModelState.NOT_INSTALLED
        }
        return AsrModelStatus(
            state = state,
            selectedProfile = AsrProfile.FAST,
            loadedProfile = if (st.loadedPackId != null) AsrProfile.FAST else null,
            downloadingProfile = null,
            downloadProgress = st.downloadProgress,
            errorMessage = st.errorMessage,
            lastLoadTimeMs = st.loadedPackId?.let { st.lastLoadTimeMs[it] },
        )
    }

    private fun recordStatus(
        requestId: String,
        clientId: String,
        packId: String,
        status: AsrRequestStatus,
        createdAt: Long,
        durationSec: Double,
        sourceBytes: Long,
        language: String?,
        error: String? = null,
    ) {
        val terminal = status != AsrRequestStatus.QUEUED && status != AsrRequestStatus.RUNNING
        val rec = AsrRequestRecord(
            requestId = requestId,
            clientId = clientId,
            modelId = "tinyasr-$packId",
            status = status,
            createdAt = createdAt,
            startedAt = createdAt,
            completedAt = if (terminal) clock() else null,
            durationSec = durationSec,
            sourceBytes = sourceBytes,
            language = language,
            error = error,
        )
        _queueState.update { cur ->
            AsrQueueSnapshot(
                queued = 0,
                runningRequestId = if (status == AsrRequestStatus.RUNNING) requestId else cur.runningRequestId.takeIf { it != requestId },
                recent = (listOf(rec) + cur.recent.filter { it.requestId != requestId }).take(50),
            )
        }
    }

    companion object {
        const val DEFAULT_IDLE_UNLOAD_TIMEOUT_MS = 60_000L
        const val DEFAULT_BEAM_WIDTH = 4
        const val DEFAULT_STREAM_CHUNK_SAMPLES = 5_120 // 320 ms @ 16 kHz
        const val LOW_RAM_THRESHOLD_MB = 4_096L
        const val HIGH_RAM_THRESHOLD_MB = 6_800L
        const val MAX_CACHED_PACKS_HIGH_RAM = 3
        const val MULTI_PACK_CHUNK_THRESHOLD_SEC = 8.0

        private fun buildSegmentsFromWords(
            words: List<TinyAsrWord>,
            fullText: String,
            durationSec: Double,
        ): List<AsrSegment> {
            if (fullText.isBlank()) return emptyList()
            val start = words.firstOrNull()?.startSec ?: 0.0
            val end = words.lastOrNull()?.endSec ?: durationSec
            return listOf(AsrSegment(id = 0, startSec = start, endSec = end, text = fullText))
        }
    }
}

/** Adapter exposing [TinyAsrEngine] via [SpeechEngineProvider] for Voice Lab & comparison runner. */
class TinyAsrSpeechEngineProvider(
    private val engine: TinyAsrEngine,
) : SpeechEngineProvider {
    override val id: String = AsrEngineKind.TINY_ASR.id
    override val kind: AsrEngineKind = AsrEngineKind.TINY_ASR
    override val displayName: String
        get() {
            val loaded = engine.modelManager.status.value.loadedPackId
            return if (loaded != null) "TinyASR ($loaded)" else "TinyASR (INT4)"
        }
    override val isInitialized: Boolean
        get() = engine.modelManager.status.value.loadedPackId != null

    override fun isModelInstalled(): Boolean = engine.modelManager.status.value.hasAnyInstalled()

    override suspend fun initialize(): Long {
        val pack = engine.selectPack(null, null)
            ?: throw IllegalStateException("No TinyASR pack installed")
        return engine.modelManager.ensureLoaded(pack.id)
    }

    override suspend fun transcribe(
        audio: ShortArray,
        sampleRate: Int,
        language: String?,
    ): SpeechEngineResult {
        val floats = shortPcmTo16kFloat(audio, sampleRate)
        return transcribeFloat(floats, language)
    }

    override suspend fun transcribeFloat(
        pcm16kMono: FloatArray,
        language: String?,
    ): SpeechEngineResult {
        val loadMs = if (!isInitialized) initialize() else 0L
        val durSec = pcm16kMono.size.toDouble() / DecodedAudio.TARGET_SAMPLE_RATE
        val (res, meta) = engine.transcribeFullContext(
            pcm = pcm16kMono,
            sampleRate = DecodedAudio.TARGET_SAMPLE_RATE,
            language = language,
        )
        return SpeechEngineResult(
            engineKind = kind,
            engineId = id,
            engineDisplayName = displayName,
            transcript = HinglishScriptConverter.convert(res.text),
            language = res.language,
            languageConfidence = res.languageConfidence,
            audioDurationSec = durSec,
            inferenceDurationMs = meta.second,
            loadTimeMs = loadMs,
        )
    }

    override suspend fun release() {
        engine.modelManager.unload()
    }
}

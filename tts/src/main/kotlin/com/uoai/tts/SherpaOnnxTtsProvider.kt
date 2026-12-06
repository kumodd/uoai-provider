package com.uoai.tts

import android.content.Context
import android.os.Debug
import com.github.csukuangfj.piper.phonemize.piperPhonemizeInitialize
import com.github.csukuangfj.piper.phonemize.piperPhonemizeText
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.getOfflineTtsConfig
import com.uoai.tts.audio.TtsAudioUtils
import com.uoai.tts.hardware.AndroidTtsHardwareDetector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/**
 * Production offline TTS provider backed by `sherpa-onnx` v2.0.3 + `piper-phonemize` v1.6.1.
 * Supports VITS / Piper (`INT8`, `FP16`, `FP32`), Kokoro (`INT8`, `FP32`), and PocketTTS
 * (`INT8`, `FP32` with zero-shot WAV voice cloning), streaming audio chunk callbacks, and
 * immediate native mid-stream cancellation.
 */
class SherpaOnnxTtsProvider(
    context: Context,
) : TtsProvider {
    override val id: String = "sherpa-onnx"
    override val displayName: String = "Sherpa-ONNX (On-Device Neural TTS)"

    private val appContext = context.applicationContext
    private val lock = Any()
    private val nativeLock = ReentrantLock()
    private val phonemizerInitialized = AtomicBoolean(false)
    private val cancelFlag = AtomicBoolean(false)
    private val synthesizingFlag = AtomicBoolean(false)

    @Volatile private var activeTts: OfflineTts? = null
    @Volatile private var activeModelDir: File? = null
    @Volatile private var activePreset: TtsModelPreset? = null

    override val isLoaded: Boolean get() = activeTts != null
    override val loadedPreset: TtsModelPreset? get() = activePreset
    override val isSynthesizing: Boolean get() = synthesizingFlag.get()

    override suspend fun load(preset: TtsModelPreset, modelDir: File, numThreads: Int): TtsLoadStats =
        withContext(Dispatchers.IO) {
            val (rssBefore, _) = AndroidTtsHardwareDetector.readProcessRssAndPeakMb()
            val nativeBefore = Debug.getNativeHeapAllocatedSize() / 1_048_576L
            val t0 = System.nanoTime()

            if (preset.requiresPhonemizer && phonemizerInitialized.compareAndSet(false, true)) {
                val initStatus = runCatching { piperPhonemizeInitialize(appContext) }.getOrElse { e ->
                    phonemizerInitialized.set(false)
                    throw IllegalStateException("Failed to initialize piper-phonemize G2P frontend: ${e.message}", e)
                }
                if (initStatus < 0) {
                    phonemizerInitialized.set(false)
                    throw IllegalStateException("piperPhonemizeInitialize returned error code $initStatus")
                }
            }

            cancelFlag.set(true)
            nativeLock.lock()
            try {
                // Free the previous native model BEFORE allocating the next one to avoid 2x RAM spikes.
                synchronized(lock) {
                    activeTts?.free()
                    activeTts = null
                    activeModelDir = null
                    activePreset = null
                }
                val config = buildOfflineConfig(preset, modelDir, numThreads.coerceIn(1, 6))
                val instance = OfflineTts(assetManager = null, config = config)
                synchronized(lock) {
                    activeTts = instance
                    activeModelDir = modelDir
                    activePreset = preset
                }
            } finally {
                nativeLock.unlock()
            }

            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            val (rssAfter, _) = AndroidTtsHardwareDetector.readProcessRssAndPeakMb()
            val nativeAfter = Debug.getNativeHeapAllocatedSize() / 1_048_576L

            TtsLoadStats(
                loadDurationMs = elapsedMs,
                rssBeforeMb = rssBefore,
                rssAfterMb = rssAfter,
                nativeHeapBeforeMb = nativeBefore,
                nativeHeapAfterMb = nativeAfter,
            )
        }

    override suspend fun unload(): TtsUnloadStats = withContext(Dispatchers.IO) {
        val (rssBefore, _) = AndroidTtsHardwareDetector.readProcessRssAndPeakMb()
        val nativeBefore = Debug.getNativeHeapAllocatedSize() / 1_048_576L

        cancelFlag.set(true)
        nativeLock.lock()
        try {
            synchronized(lock) {
                activeTts?.free()
                activeTts = null
                activeModelDir = null
                activePreset = null
            }
        } finally {
            nativeLock.unlock()
        }
        System.gc()

        val (rssAfter, _) = AndroidTtsHardwareDetector.readProcessRssAndPeakMb()
        val nativeAfter = Debug.getNativeHeapAllocatedSize() / 1_048_576L
        TtsUnloadStats(
            rssBeforeMb = rssBefore,
            rssAfterMb = rssAfter,
            nativeHeapBeforeMb = nativeBefore,
            nativeHeapAfterMb = nativeAfter,
        )
    }

    override fun cancelActiveGeneration() {
        cancelFlag.set(true)
    }

    override suspend fun synthesize(
        request: TtsSynthesisRequest,
        onChunk: suspend (samples: FloatArray, sampleRateHz: Int) -> Unit,
    ): TtsSynthesisResult = withContext(Dispatchers.IO) {
        val tts: OfflineTts
        val preset: TtsModelPreset
        val modelDir: File
        synchronized(lock) {
            tts = activeTts ?: throw TtsModelNotReadyException("No TTS model is loaded. Download and load a TTS model first.")
            preset = activePreset ?: throw TtsModelNotReadyException("No TTS model is loaded.")
            modelDir = activeModelDir ?: throw TtsModelNotReadyException("Model directory unavailable.")
        }

        val cleanText = request.text.trim()
        require(cleanText.isNotEmpty()) { "TTS input text must not be blank" }
        require(request.speed in 0.25f..3.0f) { "TTS speed must be between 0.25 and 3.0" }

        val language = resolveLanguage(preset, request.languageCode)
        val voice = resolveVoice(preset, request.voiceId, request.voiceName, language.code)

        if (request.referenceAudio != null && !preset.supportsVoiceCloning) {
            throw TtsUnsupportedFeatureException(
                "${preset.displayName} does not support zero-shot voice cloning. Select PocketTTS (INT8 or FP32) for voice cloning.",
            )
        }

        cancelFlag.set(false)
        synthesizingFlag.set(true)
        try {
            val nativeRate = runCatching { tts.sampleRate() }.getOrDefault(preset.nativeSampleRateHz).let {
                if (it > 0) it else preset.nativeSampleRateHz
            }
            val targetRate = (request.outputSampleRateHz?.takeIf { it > 0 } ?: nativeRate)
            val pocketRef = if (preset.backend == TtsBackendKind.POCKET_TTS) {
                resolvePocketReferenceAudio(request, modelDir, voice)
            } else {
                null
            }
            val segments = TtsSentenceSegmenter.split(
                cleanText,
                maxSegmentChars = 145,
                firstSegmentMaxChars = 75,
            ).ifEmpty { listOf(cleanText) }

            val chunks = ArrayList<FloatArray>(segments.size * 2)
            var chunksCount = 0
            val startNs = System.nanoTime()
            var firstAudioNs = 0L

            for (segment in segments) {
                if (cancelFlag.get()) {
                    throw TtsRequestCancelledException("TTS generation cancelled")
                }
                currentCoroutineContext().ensureActive()

                val segChannel = Channel<FloatArray>(Channel.UNLIMITED)
                var abortedByCancellation = false
                coroutineScope {
                    val synthDeferred = async(Dispatchers.IO) {
                        var emittedAny = false
                        val callback: (FloatArray) -> Int = object : Function1<FloatArray, Int> {
                            override fun invoke(rawChunk: FloatArray): Int {
                                if (cancelFlag.get()) {
                                    abortedByCancellation = true
                                    return 0
                                }
                                if (rawChunk.isNotEmpty()) {
                                    emittedAny = true
                                    segChannel.trySend(rawChunk.copyOf())
                                }
                                return if (cancelFlag.get()) 0 else 1
                            }
                        }

                        nativeLock.lock()
                        try {
                            val currentTts = synchronized(lock) { activeTts }
                            if (cancelFlag.get()) {
                                abortedByCancellation = true
                                return@async
                            }
                            if (currentTts !== tts) {
                                throw TtsModelNotReadyException("TTS model was unloaded during synthesis.")
                            }
                            val gen = when (preset.backend) {
                                TtsBackendKind.POCKET_TTS -> {
                                    val (refSamples, refSr) = pocketRef!!
                                    val genConfig = GenerationConfig(
                                        speed = request.speed,
                                        referenceAudio = refSamples,
                                        referenceSampleRate = refSr,
                                        numSteps = request.numSteps.coerceIn(1, 16),
                                        extra = mapOf("temperature" to "0.7", "chunk_size" to "15"),
                                    )
                                    currentTts.generateWithConfigAndCallback(
                                        text = segment,
                                        config = genConfig,
                                        callback = callback,
                                    )
                                }
                                TtsBackendKind.VITS, TtsBackendKind.KOKORO -> {
                                    val phonemes = phonemizeText(segment, language.phonemizerVoice)
                                    if (phonemes.isEmpty() || phonemes.all { it.isEmpty() }) {
                                        null
                                    } else {
                                        val genConfig = GenerationConfig(
                                            silenceScale = 0.2f,
                                            speed = request.speed,
                                            sid = voice.id,
                                            phonemeCodepoints = phonemes,
                                        )
                                        currentTts.generateWithConfigAndCallback(
                                            text = "",
                                            config = genConfig,
                                            callback = callback,
                                        )
                                    }
                                }
                            }
                            if (!emittedAny && gen != null && gen.samples.isNotEmpty() && !cancelFlag.get()) {
                                segChannel.trySend(gen.samples.copyOf())
                            }
                        } finally {
                            nativeLock.unlock()
                            segChannel.close()
                        }
                    }

                    try {
                        for (raw in segChannel) {
                            if (cancelFlag.get()) {
                                abortedByCancellation = true
                                break
                            }
                            val outChunk = if (targetRate != nativeRate) {
                                TtsAudioUtils.resampleLinear(raw, nativeRate, targetRate)
                            } else {
                                raw
                            }
                            if (outChunk.isEmpty()) continue
                            if (firstAudioNs == 0L) {
                                firstAudioNs = System.nanoTime()
                            }
                            chunks += outChunk
                            chunksCount++
                            onChunk(outChunk, targetRate)
                        }
                    } catch (t: Throwable) {
                        cancelFlag.set(true)
                        throw t
                    } finally {
                        synthDeferred.await()
                    }
                }

                if (abortedByCancellation || cancelFlag.get()) {
                    throw TtsRequestCancelledException("TTS generation cancelled")
                }
            }

            if (cancelFlag.get()) {
                throw TtsRequestCancelledException("TTS generation cancelled")
            }
            currentCoroutineContext().ensureActive()

            val mergedSamples = if (chunks.isNotEmpty()) {
                TtsAudioUtils.mergeChunks(chunks)
            } else {
                FloatArray(0)
            }
            if (mergedSamples.isEmpty()) {
                throw IllegalStateException("TTS generated empty audio for the provided text.")
            }
            val endNs = System.nanoTime()
            if (firstAudioNs == 0L) firstAudioNs = endNs

            val ttfaMs = ((firstAudioNs - startNs) / 1_000_000L).coerceAtLeast(1L)
            val totalMs = ((endNs - startNs) / 1_000_000L).coerceAtLeast(1L)
            val audioDurationMs = ((mergedSamples.size.toLong() * 1000L) / targetRate).coerceAtLeast(1L)
            val rtf = totalMs.toFloat() / audioDurationMs.toFloat()

            val (rssMb, peakRssMb) = AndroidTtsHardwareDetector.readProcessRssAndPeakMb()
            val nativeHeapMb = Debug.getNativeHeapAllocatedSize() / 1_048_576L
            val encoded = TtsAudioUtils.encode(mergedSamples, targetRate, request.outputFormat)

            TtsSynthesisResult(
                samples = mergedSamples,
                sampleRateHz = targetRate,
                nativeSampleRateHz = nativeRate,
                encodedBytes = encoded,
                format = request.outputFormat,
                voiceUsed = voice,
                languageUsed = language,
                metrics = TtsInferenceMetrics(
                    presetId = preset.id,
                    precision = preset.precision,
                    timeToFirstAudioMs = ttfaMs,
                    totalGenerationTimeMs = totalMs,
                    audioDurationMs = audioDurationMs,
                    realTimeFactor = rtf,
                    peakSystemRssMb = maxOf(rssMb, peakRssMb),
                    nativeHeapAllocatedMb = nativeHeapMb,
                    peakGpuVramMb = 0L,
                    sampleRateHz = targetRate,
                    sampleCount = mergedSamples.size,
                    chunksEmitted = chunksCount.coerceAtLeast(1),
                    executionBackend = "CPU (sherpa-onnx ONNX Runtime ARM64)",
                ),
            )
        } finally {
            synthesizingFlag.set(false)
        }
    }

    private fun phonemizeText(text: String, voice: String): Array<IntArray> {
        val result = piperPhonemizeText(text, voice)
            ?: throw IllegalStateException("piper-phonemize failed for voice '$voice'")
        return try {
            Array(result.numSentences) { i -> result.getPhonemes(i) }
        } finally {
            result.close()
        }
    }

    private fun resolvePocketReferenceAudio(
        request: TtsSynthesisRequest,
        modelDir: File,
        voice: TtsVoiceOption,
    ): Pair<FloatArray, Int> {
        val custom = request.referenceAudio
        val customSr = request.referenceSampleRate
        if (custom != null && customSr != null && customSr > 0) {
            return custom to customSr
        }
        val bundledName = if (voice.name.contains("loona", ignoreCase = true)) "loona.wav" else "bria.wav"
        val wavFile = File(modelDir, "test_wavs/$bundledName").takeIf { it.isFile }
            ?: File(modelDir, "test_wavs").listFiles()?.firstOrNull { it.extension == "wav" }
            ?: throw IllegalStateException("PocketTTS reference WAV missing in ${modelDir.absolutePath}/test_wavs")
        return TtsAudioUtils.decodeWavFile(wavFile)
    }

    private fun resolveLanguage(preset: TtsModelPreset, requestedCode: String?): TtsLanguageOption {
        val clean = requestedCode?.trim()?.lowercase()
        if (!clean.isNullOrEmpty()) {
            preset.languages.firstOrNull {
                it.code.equals(clean, ignoreCase = true) ||
                    it.phonemizerVoice.equals(clean, ignoreCase = true) ||
                    it.code.startsWith("$clean-") ||
                    clean.startsWith("${it.code}-")
            }?.let { return it }
            throw TtsUnsupportedFeatureException(
                "Language '$requestedCode' is not supported by ${preset.displayName}. Supported: ${preset.languages.joinToString { it.code }}",
            )
        }
        return preset.languages.first()
    }

    private fun resolveVoice(
        preset: TtsModelPreset,
        requestedId: Int?,
        requestedName: String?,
        languageCode: String,
    ): TtsVoiceOption {
        if (!requestedName.isNullOrBlank()) {
            preset.voices.firstOrNull { it.name.equals(requestedName.trim(), ignoreCase = true) }?.let { return it }
        }
        if (requestedId != null) {
            preset.voices.firstOrNull { it.id == requestedId }?.let { return it }
        }
        return preset.voices.firstOrNull { it.languageCode.equals(languageCode, ignoreCase = true) }
            ?: preset.voices.first()
    }

    companion object {
        internal fun buildOfflineConfig(preset: TtsModelPreset, modelDir: File, numThreads: Int) = when (preset.backend) {
            TtsBackendKind.VITS -> {
                val onnx = findOnnx(modelDir, "model.int8.onnx", "model.onnx")
                getOfflineTtsConfig(
                    modelDir = modelDir.absolutePath,
                    modelName = onnx.name,
                    numThreads = numThreads,
                )
            }
            TtsBackendKind.KOKORO -> {
                val onnx = findOnnx(modelDir, "model.int8.onnx", "model.onnx")
                val lexicons = listOf("lexicon-us-en.txt", "lexicon-gb-en.txt", "lexicon-zh.txt")
                    .filter { File(modelDir, it).isFile }
                    .joinToString(",")
                getOfflineTtsConfig(
                    modelDir = modelDir.absolutePath,
                    modelName = onnx.name,
                    voices = "voices.bin",
                    lexicon = lexicons,
                    numThreads = numThreads,
                )
            }
            TtsBackendKind.POCKET_TTS -> {
                val lmFlow = pickExisting(modelDir, "lm_flow.int8.onnx", "lm_flow.onnx").name
                val lmMain = pickExisting(modelDir, "lm_main.int8.onnx", "lm_main.onnx").name
                val decoder = pickExisting(modelDir, "decoder.int8.onnx", "decoder.onnx").name
                getOfflineTtsConfig(
                    modelDir = modelDir.absolutePath,
                    isPocket = true,
                    lmFlow = lmFlow,
                    lmMain = lmMain,
                    pocketEncoder = "encoder.onnx",
                    pocketDecoder = decoder,
                    textConditioner = "text_conditioner.onnx",
                    vocabJson = "vocab.json",
                    tokenScoresJson = "token_scores.json",
                    numThreads = numThreads,
                )
            }
        }

        private fun pickExisting(dir: File, vararg names: String): File =
            names.map { File(dir, it) }.firstOrNull { it.isFile }
                ?: throw IllegalStateException("Missing expected model file in ${dir.name}: ${names.joinToString(" or ")}")

        private fun findOnnx(dir: File, vararg preferred: String): File =
            preferred.map { File(dir, it) }.firstOrNull { it.isFile }
                ?: dir.listFiles()?.firstOrNull { it.isFile && it.extension == "onnx" }
                ?: throw IllegalStateException("No .onnx model file found in ${dir.absolutePath}")
    }
}

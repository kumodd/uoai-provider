package com.uoai.tts

import com.uoai.tts.audio.TtsAudioUtils
import com.uoai.tts.audio.TtsAudioValidation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.atomic.AtomicLong

sealed interface TtsStreamEvent {
    data class Started(val requestId: String, val presetId: String, val sampleRateHz: Int) : TtsStreamEvent
    data class AudioChunk(val requestId: String, val samples: FloatArray, val sampleRateHz: Int) : TtsStreamEvent
    data class Completed(val requestId: String, val result: TtsSynthesisResult) : TtsStreamEvent
    data class Cancelled(val requestId: String) : TtsStreamEvent
    data class Error(val requestId: String, val error: Throwable) : TtsStreamEvent
}

@Serializable
data class TtsBenchmarkSample(
    val label: String,
    val textChars: Int,
    val validation: TtsAudioValidation,
    val metrics: TtsInferenceMetrics,
)

@Serializable
data class TtsBenchmarkReport(
    val presetId: String,
    val precision: TtsPrecision,
    val shortSample: TtsBenchmarkSample,
    val longSample: TtsBenchmarkSample,
    val rssBeforeLoadMb: Long?,
    val rssAfterLoadMb: Long?,
    val rssBeforeUnloadMb: Long,
    val rssAfterUnloadMb: Long,
    val nativeHeapBeforeUnloadMb: Long,
    val nativeHeapAfterUnloadMb: Long,
)

interface TtsEngine {
    val activeRequestId: StateFlow<String?>
    val lastMetrics: StateFlow<TtsInferenceMetrics?>
    suspend fun synthesize(request: TtsSynthesisRequest): TtsSynthesisResult
    fun synthesizeStream(request: TtsSynthesisRequest): Flow<TtsStreamEvent>
    fun cancel(requestId: String? = null): Boolean
    suspend fun runBenchmarkSuite(
        presetId: String,
        shortText: String,
        longText: String,
        languageCode: String? = null,
        voiceName: String? = null,
    ): TtsBenchmarkReport
}

/**
 * Serialized, cancellable TTS engine coordinating synthesis requests onto a single native worker
 * while measuring TTFA, total generation latency, RTF, process RSS, and unload memory release.
 */
class DefaultTtsEngine(
    private val modelManager: TtsModelManager,
    private val provider: TtsProvider,
    private val scope: CoroutineScope,
    private val maxQueuedRequests: Int = 8,
    private val clock: () -> Long = System::currentTimeMillis,
) : TtsEngine {

    private class Ticket(
        val seq: Long,
        val request: TtsSynthesisRequest,
        val events: Channel<TtsStreamEvent>,
        @Volatile var cancelled: Boolean = false,
    ) : Comparable<Ticket> {
        override fun compareTo(other: Ticket): Int {
            val byPrio = other.request.priority.compareTo(request.priority)
            return if (byPrio != 0) byPrio else seq.compareTo(other.seq)
        }
    }

    private val seqGen = AtomicLong(0)
    private val queue = PriorityBlockingQueue<Ticket>()
    private val notify = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var currentTicket: Ticket? = null

    private val _activeRequestId = MutableStateFlow<String?>(null)
    override val activeRequestId: StateFlow<String?> = _activeRequestId.asStateFlow()

    private val _lastMetrics = MutableStateFlow<TtsInferenceMetrics?>(null)
    override val lastMetrics: StateFlow<TtsInferenceMetrics?> = _lastMetrics.asStateFlow()

    private val _metricsHistory = MutableStateFlow<List<TtsInferenceMetrics>>(emptyList())
    val metricsHistory: StateFlow<List<TtsInferenceMetrics>> = _metricsHistory.asStateFlow()

    init {
        scope.launch {
            for (ignored in notify) {
                while (true) {
                    val ticket = queue.poll() ?: break
                    processTicket(ticket)
                }
            }
        }
    }

    override suspend fun synthesize(request: TtsSynthesisRequest): TtsSynthesisResult {
        var result: TtsSynthesisResult? = null
        var failure: Throwable? = null
        synthesizeStream(request).collect { evt ->
            when (evt) {
                is TtsStreamEvent.Completed -> result = evt.result
                is TtsStreamEvent.Cancelled -> failure = TtsRequestCancelledException("TTS synthesis cancelled")
                is TtsStreamEvent.Error -> failure = evt.error
                else -> Unit
            }
        }
        failure?.let { throw it }
        return result ?: throw IllegalStateException("TTS stream completed without result")
    }

    override fun synthesizeStream(request: TtsSynthesisRequest): Flow<TtsStreamEvent> = flow {
        if (!provider.isLoaded) {
            throw TtsModelNotReadyException("No TTS model loaded. Load a TTS model first.")
        }
        if (queue.size >= maxQueuedRequests) {
            throw TtsQueueFullException("TTS queue full ($maxQueuedRequests pending requests)")
        }
        val ch = Channel<TtsStreamEvent>(Channel.UNLIMITED)
        val ticket = Ticket(seq = seqGen.incrementAndGet(), request = request, events = ch)
        queue.put(ticket)
        notify.trySend(Unit)
        try {
            for (evt in ch) {
                emit(evt)
            }
        } finally {
            cancelTicket(ticket)
        }
    }

    override fun cancel(requestId: String?): Boolean {
        val active = currentTicket
        if (requestId == null || active?.request?.requestId == requestId) {
            if (active != null) {
                cancelTicket(active)
                return true
            }
        }
        if (requestId != null) {
            val queued = queue.firstOrNull { it.request.requestId == requestId }
            if (queued != null) {
                cancelTicket(queued)
                queue.remove(queued)
                return true
            }
        }
        return false
    }

    private fun cancelTicket(ticket: Ticket) {
        if (ticket.cancelled) return
        ticket.cancelled = true
        if (currentTicket === ticket) {
            provider.cancelActiveGeneration()
        }
    }

    private suspend fun processTicket(ticket: Ticket) {
        if (ticket.cancelled) {
            ticket.events.trySend(TtsStreamEvent.Cancelled(ticket.request.requestId))
            ticket.events.close()
            return
        }
        currentTicket = ticket
        _activeRequestId.value = ticket.request.requestId
        try {
            val loaded = provider.loadedPreset
                ?: throw TtsModelNotReadyException("TTS provider unloaded before synthesis started")
            val outRate = ticket.request.outputSampleRateHz ?: loaded.nativeSampleRateHz
            ticket.events.trySend(TtsStreamEvent.Started(ticket.request.requestId, loaded.id, outRate))

            val res = provider.synthesize(ticket.request) { chunk, sr ->
                if (!ticket.cancelled) {
                    ticket.events.trySend(TtsStreamEvent.AudioChunk(ticket.request.requestId, chunk, sr))
                }
            }
            if (ticket.cancelled) {
                ticket.events.trySend(TtsStreamEvent.Cancelled(ticket.request.requestId))
            } else {
                _lastMetrics.value = res.metrics
                _metricsHistory.value = (_metricsHistory.value + res.metrics).takeLast(20)
                ticket.events.trySend(TtsStreamEvent.Completed(ticket.request.requestId, res))
            }
        } catch (c: CancellationException) {
            ticket.events.trySend(TtsStreamEvent.Cancelled(ticket.request.requestId))
        } catch (t: Throwable) {
            ticket.events.trySend(TtsStreamEvent.Error(ticket.request.requestId, t))
        } finally {
            currentTicket = null
            _activeRequestId.value = null
            ticket.events.close()
        }
    }

    override suspend fun runBenchmarkSuite(
        presetId: String,
        shortText: String,
        longText: String,
        languageCode: String?,
        voiceName: String?,
    ): TtsBenchmarkReport {
        if (provider.loadedPreset?.id != presetId) {
            modelManager.load(presetId)
        }
        val loadedPreset = provider.loadedPreset
            ?: throw TtsModelNotReadyException("Unable to load preset $presetId for benchmark")
        val loadStats = modelManager.status.value.lastLoadStats

        val shortRes = synthesize(
            TtsSynthesisRequest(
                requestId = "bench-short-${clock()}",
                text = shortText,
                presetId = presetId,
                languageCode = languageCode,
                voiceName = voiceName,
            ),
        )
        val shortVal = TtsAudioUtils.validateAudio(shortRes.samples, shortRes.sampleRateHz)
        check(shortVal.valid) { "Short benchmark audio invalid: ${shortVal.issue}" }

        val longRes = synthesize(
            TtsSynthesisRequest(
                requestId = "bench-long-${clock()}",
                text = longText,
                presetId = presetId,
                languageCode = languageCode,
                voiceName = voiceName,
            ),
        )
        val longVal = TtsAudioUtils.validateAudio(longRes.samples, longRes.sampleRateHz)
        check(longVal.valid) { "Long benchmark audio invalid: ${longVal.issue}" }

        val unloadStats = modelManager.unload()

        return TtsBenchmarkReport(
            presetId = presetId,
            precision = loadedPreset.precision,
            shortSample = TtsBenchmarkSample(
                label = "Short",
                textChars = shortText.length,
                validation = shortVal,
                metrics = shortRes.metrics,
            ),
            longSample = TtsBenchmarkSample(
                label = "Long",
                textChars = longText.length,
                validation = longVal,
                metrics = longRes.metrics,
            ),
            rssBeforeLoadMb = loadStats?.rssBeforeMb,
            rssAfterLoadMb = loadStats?.rssAfterMb,
            rssBeforeUnloadMb = unloadStats.rssBeforeMb,
            rssAfterUnloadMb = unloadStats.rssAfterMb,
            nativeHeapBeforeUnloadMb = unloadStats.nativeHeapBeforeMb,
            nativeHeapAfterUnloadMb = unloadStats.nativeHeapAfterMb,
        )
    }
}

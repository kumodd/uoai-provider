package com.uoai.tts

import com.uoai.tts.audio.TtsAudioUtils
import kotlinx.coroutines.delay
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.sin

/** Deterministic synthetic-waveform TTS provider for JVM unit tests and scheduler verification. */
class MockTtsProvider(
    private val chunkDelayMs: Long = 2L,
) : TtsProvider {
    override val id: String = "mock-tts"
    override val displayName: String = "Mock TTS (Test)"

    @Volatile private var _loadedPreset: TtsModelPreset? = null
    private val cancelled = AtomicBoolean(false)

    override val isLoaded: Boolean get() = _loadedPreset != null
    override val loadedPreset: TtsModelPreset? get() = _loadedPreset

    var loadCount = 0
        private set
    var unloadCount = 0
        private set

    override suspend fun load(preset: TtsModelPreset, modelDir: File, numThreads: Int): TtsLoadStats {
        loadCount++
        _loadedPreset = preset
        return TtsLoadStats(loadDurationMs = 15L, rssBeforeMb = 120L, rssAfterMb = 180L, nativeHeapBeforeMb = 16L, nativeHeapAfterMb = 48L)
    }

    override suspend fun unload(): TtsUnloadStats {
        unloadCount++
        _loadedPreset = null
        return TtsUnloadStats(rssBeforeMb = 180L, rssAfterMb = 122L, nativeHeapBeforeMb = 48L, nativeHeapAfterMb = 18L)
    }

    override fun cancelActiveGeneration() {
        cancelled.set(true)
    }

    override suspend fun synthesize(
        request: TtsSynthesisRequest,
        onChunk: suspend (samples: FloatArray, sampleRateHz: Int) -> Unit,
    ): TtsSynthesisResult {
        val preset = _loadedPreset ?: throw TtsModelNotReadyException("Mock TTS not loaded")
        val text = request.text.trim()
        require(text.isNotEmpty()) { "Input text must not be blank" }
        val lang = request.languageCode?.let { code ->
            preset.languages.firstOrNull { it.code.equals(code, ignoreCase = true) }
                ?: throw TtsUnsupportedFeatureException("Unsupported language: $code")
        } ?: preset.languages.first()
        if (request.referenceAudio != null && !preset.supportsVoiceCloning) {
            throw TtsUnsupportedFeatureException("${preset.displayName} does not support voice cloning")
        }
        val voice = request.voiceName?.let { vn -> preset.voices.firstOrNull { it.name.equals(vn, ignoreCase = true) } }
            ?: request.voiceId?.let { id -> preset.voices.firstOrNull { it.id == id } }
            ?: preset.voices.first()

        cancelled.set(false)
        val nativeSr = preset.nativeSampleRateHz
        val outSr = request.outputSampleRateHz?.takeIf { it > 0 } ?: nativeSr
        val chunkCount = (text.length / 20).coerceIn(2, 6)
        val chunkFrames = outSr / 10
        val chunks = mutableListOf<FloatArray>()
        val freq = if (preset.precision == TtsPrecision.INT8) 440.0 else 442.0

        val t0 = System.nanoTime()
        var firstNs = 0L
        for (c in 0 until chunkCount) {
            if (cancelled.get()) throw TtsRequestCancelledException("TTS cancelled")
            delay(chunkDelayMs)
            if (cancelled.get()) throw TtsRequestCancelledException("TTS cancelled")
            val chunk = FloatArray(chunkFrames) { i ->
                val t = (c * chunkFrames + i).toDouble() / outSr
                (0.25 * sin(2.0 * PI * freq * t)).toFloat()
            }
            if (firstNs == 0L) firstNs = System.nanoTime()
            chunks += chunk
            onChunk(chunk, outSr)
        }
        val t1 = System.nanoTime()
        val merged = TtsAudioUtils.mergeChunks(chunks)
        val durationMs = ((merged.size.toLong() * 1000L) / outSr).coerceAtLeast(1L)
        val totalMs = ((t1 - t0) / 1_000_000L).coerceAtLeast(1L)
        val ttfaMs = ((firstNs - t0) / 1_000_000L).coerceAtLeast(1L)

        return TtsSynthesisResult(
            samples = merged,
            sampleRateHz = outSr,
            nativeSampleRateHz = nativeSr,
            encodedBytes = TtsAudioUtils.encode(merged, outSr, request.outputFormat),
            format = request.outputFormat,
            voiceUsed = voice,
            languageUsed = lang,
            metrics = TtsInferenceMetrics(
                presetId = preset.id,
                precision = preset.precision,
                timeToFirstAudioMs = ttfaMs,
                totalGenerationTimeMs = totalMs,
                audioDurationMs = durationMs,
                realTimeFactor = totalMs.toFloat() / durationMs.toFloat(),
                peakSystemRssMb = 190L,
                nativeHeapAllocatedMb = 52L,
                peakGpuVramMb = 0L,
                sampleRateHz = outSr,
                sampleCount = merged.size,
                chunksEmitted = chunks.size,
                executionBackend = "Mock CPU",
            ),
        )
    }
}

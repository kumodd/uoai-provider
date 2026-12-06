package com.uoai.tts

import com.uoai.tts.audio.TtsAudioFormat
import kotlinx.serialization.Serializable
import java.io.File

@Serializable
data class TtsProviderCapabilities(
    val streaming: Boolean,
    val voiceCloning: Boolean,
    val languages: List<TtsLanguageOption>,
    val voices: List<TtsVoiceOption>,
    val supportedFormats: List<TtsAudioFormat> = TtsAudioFormat.entries,
    val nativeSampleRateHz: Int,
)

data class TtsSynthesisRequest(
    val requestId: String,
    val text: String,
    val presetId: String? = null,
    val voiceId: Int? = null,
    val voiceName: String? = null,
    val languageCode: String? = null,
    val speed: Float = 1.0f,
    val outputSampleRateHz: Int? = null,
    val outputFormat: TtsAudioFormat = TtsAudioFormat.WAV,
    val referenceAudio: FloatArray? = null,
    val referenceSampleRate: Int? = null,
    val referenceText: String? = null,
    val numSteps: Int = 5,
    val priority: Int = 0,
)

@Serializable
data class TtsInferenceMetrics(
    val presetId: String,
    val precision: TtsPrecision,
    val timeToFirstAudioMs: Long,
    val totalGenerationTimeMs: Long,
    val audioDurationMs: Long,
    val realTimeFactor: Float,
    val peakSystemRssMb: Long,
    val nativeHeapAllocatedMb: Long,
    val peakGpuVramMb: Long = 0L,
    val sampleRateHz: Int,
    val sampleCount: Int,
    val chunksEmitted: Int,
    val executionBackend: String,
)

data class TtsLoadStats(
    val loadDurationMs: Long,
    val rssBeforeMb: Long,
    val rssAfterMb: Long,
    val nativeHeapBeforeMb: Long,
    val nativeHeapAfterMb: Long,
)

data class TtsUnloadStats(
    val rssBeforeMb: Long,
    val rssAfterMb: Long,
    val nativeHeapBeforeMb: Long,
    val nativeHeapAfterMb: Long,
)

data class TtsSynthesisResult(
    val samples: FloatArray,
    val sampleRateHz: Int,
    val nativeSampleRateHz: Int,
    val encodedBytes: ByteArray,
    val format: TtsAudioFormat,
    val voiceUsed: TtsVoiceOption,
    val languageUsed: TtsLanguageOption,
    val metrics: TtsInferenceMetrics,
)

class TtsModelNotReadyException(message: String) : IllegalStateException(message)
class TtsInsufficientMemoryException(message: String) : IllegalStateException(message)
class TtsRequestCancelledException(message: String) : java.util.concurrent.CancellationException(message)
class TtsUnsupportedFeatureException(message: String) : IllegalArgumentException(message)
class TtsQueueFullException(message: String) : IllegalStateException(message)

/**
 * Modular Text-to-Speech backend provider contract.
 * Implementations isolate native/ONNX/engine details from HTTP routes and Compose UI.
 */
interface TtsProvider {
    val id: String
    val displayName: String
    val isLoaded: Boolean
    val loadedPreset: TtsModelPreset?
    val isSynthesizing: Boolean get() = false

    fun capabilitiesFor(preset: TtsModelPreset): TtsProviderCapabilities = TtsProviderCapabilities(
        streaming = preset.supportsStreaming,
        voiceCloning = preset.supportsVoiceCloning,
        languages = preset.languages,
        voices = preset.voices,
        nativeSampleRateHz = preset.nativeSampleRateHz,
    )

    suspend fun load(preset: TtsModelPreset, modelDir: File, numThreads: Int = 2): TtsLoadStats
    suspend fun unload(): TtsUnloadStats

    suspend fun synthesize(
        request: TtsSynthesisRequest,
        onChunk: suspend (samples: FloatArray, sampleRateHz: Int) -> Unit = { _, _ -> },
    ): TtsSynthesisResult

    fun cancelActiveGeneration()
}

class TtsProviderRegistry(
    private val providers: List<TtsProvider>,
) {
    fun defaultProvider(): TtsProvider = providers.first()
    fun all(): List<TtsProvider> = providers
    fun findById(id: String?): TtsProvider? =
        providers.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) }
}

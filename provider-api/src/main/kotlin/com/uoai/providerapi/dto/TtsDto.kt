package com.uoai.providerapi.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class TtsSpeechRequestDto(
    val model: String? = null,
    val input: String,
    val voice: String? = null,
    val language: String? = null,
    val speed: Float = 1.0f,
    @SerialName("response_format") val responseFormat: String? = "wav",
    @SerialName("sample_rate") val sampleRate: Int? = null,
    val stream: Boolean = false,
    @SerialName("reference_audio_base64") val referenceAudioBase64: String? = null,
    @SerialName("reference_sample_rate") val referenceSampleRate: Int? = null,
)

@Serializable
data class TtsHardwareSummaryDto(
    @SerialName("total_ram_mb") val totalRamMb: Long,
    @SerialName("available_ram_mb") val availableRamMb: Long,
    @SerialName("used_ram_mb") val usedRamMb: Long,
    @SerialName("gpu_available") val gpuAvailable: Boolean,
    @SerialName("gpu_name") val gpuName: String,
    @SerialName("dedicated_vram_available_mb") val dedicatedVramAvailableMb: Long? = null,
    @SerialName("cpu_architecture") val cpuArchitecture: String,
    @SerialName("os") val os: String,
    @SerialName("execution_backend") val executionBackend: String,
)

@Serializable
data class TtsPresetSummaryDto(
    val id: String,
    @SerialName("family_id") val familyId: String,
    val name: String,
    val precision: String,
    val backend: String,
    @SerialName("native_sample_rate_hz") val nativeSampleRateHz: Int,
    @SerialName("supports_streaming") val supportsStreaming: Boolean,
    @SerialName("supports_voice_cloning") val supportsVoiceCloning: Boolean,
    val languages: List<String>,
    val voices: List<String>,
    val installed: Boolean,
    val loaded: Boolean,
    @SerialName("recommended") val recommended: Boolean,
    @SerialName("estimated_ram_mb") val estimatedRamMb: Long,
    @SerialName("compatibility_status") val compatibilityStatus: String,
)

@Serializable
data class TtsModelsResponseDto(
    val hardware: TtsHardwareSummaryDto,
    @SerialName("loaded_model_id") val loadedModelId: String?,
    val data: List<TtsPresetSummaryDto>,
)

@Serializable
data class TtsCompatRowDto(
    val presetId: String,
    val precision: String,
    @SerialName("estimated_ram_mb") val estimatedRamMb: Long,
    @SerialName("available_ram_mb") val availableRamMb: Long,
    val status: String,
    val reason: String,
)

@Serializable
data class TtsRecommendationResponseDto(
    @SerialName("family_id") val familyId: String,
    @SerialName("family_name") val familyName: String,
    val hardware: TtsHardwareSummaryDto,
    @SerialName("recommended_preset_id") val recommendedPresetId: String?,
    val reason: String,
    @SerialName("execution_note") val executionNote: String,
    val configurations: List<TtsCompatRowDto>,
)

@Serializable
data class TtsModelControlRequestDto(
    @SerialName("model_id") val modelId: String,
    @SerialName("override_memory_guard") val overrideMemoryGuard: Boolean = false,
)

@Serializable
data class TtsModelControlResponseDto(
    val status: String,
    @SerialName("model_id") val modelId: String?,
    @SerialName("rss_before_mb") val rssBeforeMb: Long? = null,
    @SerialName("rss_after_mb") val rssAfterMb: Long? = null,
)

package com.uoai.inference

/** Lifecycle states of the single shared model instance (FR-01). */
enum class ModelState {
    NOT_INSTALLED, DOWNLOADING, VERIFYING, LOADING, READY, GENERATING, UNLOADING, ERROR
}

data class ModelInfo(
    val id: String,
    val name: String,
    val version: String?,
    val format: String?,
    val quantization: String?,
    val fileSizeBytes: Long?,
)

/** Explicit runtime-verified input modalities and safety guards for the active or selected model. */
data class ModelCapabilities(
    val text: Boolean = true,
    val documentContext: Boolean = true,
    val vision: Boolean = false,
    val audio: Boolean = false,
    val video: Boolean = false,
    val isGemma4: Boolean = false,
    val maxVisionFrames: Int = 0,
    val nativeMetadataVerified: Boolean = false,
    val videoUnsupportedReason: String? = null,
    val visionUnsupportedReason: String? = null,
    val audioUnsupportedReason: String? = null,
) {
    fun summaryLabel(): String = buildList {
        add("Text")
        if (documentContext) add("Docs")
        if (vision) add("Images")
        if (audio) add("Audio")
        if (video) add("Video")
    }.joinToString(" · ")
}

/** Observable snapshot of the model manager. */
data class ModelStatus(
    val state: ModelState = ModelState.NOT_INSTALLED,
    val model: ModelInfo? = null,
    val loadProgress: Float? = null,
    val errorMessage: String? = null,
    val loadedConfig: RuntimeLoadConfig? = null,
    val supportsAudioInput: Boolean = false,
    val capabilities: ModelCapabilities = ModelCapabilities(),
    val downloadingFileName: String? = null,
)

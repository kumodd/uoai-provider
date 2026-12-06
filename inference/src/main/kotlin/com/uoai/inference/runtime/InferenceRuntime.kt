package com.uoai.inference.runtime

import com.uoai.inference.ChatMessage
import com.uoai.inference.ModelCapabilities
import com.uoai.inference.ModelCatalog
import com.uoai.inference.MultimodalImageInput
import com.uoai.inference.RuntimeLoadConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.io.File

data class GenerationParams(
    val temperature: Float = 0.7f,
    val maxTokens: Int = 2048,
    val topP: Float? = null,
    val topK: Int? = null,
)

/**
 * Replaceable runtime abstraction. Implementations own the native model instance.
 * Only the inference module may call it; the HTTP layer must go through [com.uoai.inference.InferenceEngine].
 */
interface InferenceRuntime {
    val isLoaded: Boolean
    val loadedConfig: RuntimeLoadConfig? get() = null
    /** True when the currently loaded native model accepts multimodal audio input (e.g. Gemma 4). */
    val supportsAudioInput: Boolean get() = false
    val activeCapabilities: ModelCapabilities
        get() = ModelCapabilities(
            text = true,
            documentContext = true,
            audio = supportsAudioInput,
        )

    /** Inspects the on-disk bundle metadata without loading weights into RAM. */
    fun inspectCapabilities(modelPath: String): ModelCapabilities {
        val fileName = File(modelPath).name
        val preset = ModelCatalog.findByFileName(fileName)
        val isGemma4 = ModelCatalog.inferModelId(fileName).startsWith("gemma-4")
        return ModelCapabilities(
            text = true,
            documentContext = true,
            vision = false,
            audio = preset?.supportsAudioInput ?: false,
            video = false,
            isGemma4 = isGemma4,
            videoUnsupportedReason = "Video analysis requires a Gemma 4 bundle with verified native video and vision capabilities.",
            visionUnsupportedReason = "Vision capability metadata not yet verified for $fileName.",
            audioUnsupportedReason = if (preset?.supportsAudioInput == true) null else "Model $fileName does not support direct audio input.",
        )
    }

    suspend fun load(modelPath: String, config: RuntimeLoadConfig = RuntimeLoadConfig())
    suspend fun unload()

    /** Emits generated text chunks. Cancelling collection must cancel generation. */
    fun generate(prompt: String, params: GenerationParams): Flow<String>

    /** Message-aware generation hook used by engines to support native chat runtimes like LiteRT-LM. */
    fun generateMessages(messages: List<ChatMessage>, params: GenerationParams): Flow<String> =
        generate(GemmaPromptFormatter.format(messages), params)

    /** Multimodal audio + text generation hook (WAV PCM16 bytes). */
    fun generateWithAudio(
        messages: List<ChatMessage>,
        audioWavBytes: ByteArray,
        params: GenerationParams,
    ): Flow<String> = flow {
        throw UnsupportedOperationException(
            "Loaded LLM does not support native audio input. Load a multimodal Gemma 4 (.litertlm) model.",
        )
    }

    /** Unified multimodal generation hook supporting images/video keyframes and optional audio. */
    fun generateMultimodal(
        messages: List<ChatMessage>,
        images: List<MultimodalImageInput>,
        audioWavBytes: ByteArray?,
        params: GenerationParams,
    ): Flow<String> {
        if (images.isNotEmpty() && !activeCapabilities.vision) {
            return flow {
                throw UnsupportedOperationException(
                    activeCapabilities.visionUnsupportedReason
                        ?: "Loaded LLM does not support image/vision input.",
                )
            }
        }
        return when {
            audioWavBytes != null && images.isEmpty() -> generateWithAudio(messages, audioWavBytes, params)
            images.isNotEmpty() -> flow {
                throw UnsupportedOperationException(
                    "Loaded runtime does not support image inputs.",
                )
            }
            else -> generateMessages(messages, params)
        }
    }
}

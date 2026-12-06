package com.uoai.inference.runtime

import com.uoai.inference.ChatMessage
import com.uoai.inference.ModelCapabilities
import com.uoai.inference.ModelCatalog
import com.uoai.inference.MultimodalImageInput
import com.uoai.inference.RuntimeLoadConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.io.File

/** Test/UI-development runtime only. Never the production runtime. */
class MockInferenceRuntime(
    private val tokenDelayMs: Long = 0,
    private val audioCapable: Boolean = false,
    private val visionCapable: Boolean = false,
    private val videoCapable: Boolean = false,
    private val simulateGemma4: Boolean = audioCapable || visionCapable || videoCapable,
) : InferenceRuntime {
    override var isLoaded: Boolean = false
        private set
    override var loadedConfig: RuntimeLoadConfig? = null
        private set
    override val supportsAudioInput: Boolean
        get() = isLoaded && audioCapable

    override val activeCapabilities: ModelCapabilities
        get() = ModelCapabilities(
            text = true,
            documentContext = true,
            vision = isLoaded && visionCapable,
            audio = isLoaded && audioCapable,
            video = isLoaded && simulateGemma4 && visionCapable && videoCapable,
            isGemma4 = simulateGemma4,
            maxVisionFrames = if (visionCapable) 8 else 0,
            nativeMetadataVerified = true,
            videoUnsupportedReason = if (isLoaded && simulateGemma4 && visionCapable && !videoCapable) {
                "Loaded Gemma 4 model does not declare native video support."
            } else if (!simulateGemma4 || !videoCapable) {
                "Video analysis requires a Gemma 4 model with verified native video and vision capabilities."
            } else null,
            visionUnsupportedReason = if (visionCapable) null else "Loaded model does not support image input.",
            audioUnsupportedReason = if (audioCapable) null else "Loaded model does not support audio input.",
        )

    override fun inspectCapabilities(modelPath: String): ModelCapabilities {
        val name = File(modelPath).name
        val isGemma4 = simulateGemma4 || ModelCatalog.inferModelId(name).startsWith("gemma-4")
        return ModelCapabilities(
            text = true,
            documentContext = true,
            vision = visionCapable,
            audio = audioCapable,
            video = isGemma4 && visionCapable && videoCapable,
            isGemma4 = isGemma4,
            maxVisionFrames = if (visionCapable) 8 else 0,
            nativeMetadataVerified = true,
            videoUnsupportedReason = if (isGemma4 && visionCapable && videoCapable) null
            else "Video analysis requires a Gemma 4 model with verified native video and vision capabilities.",
            visionUnsupportedReason = if (visionCapable) null else "Selected model does not declare image input.",
            audioUnsupportedReason = if (audioCapable) null else "Selected model does not declare audio input.",
        )
    }

    override suspend fun load(modelPath: String, config: RuntimeLoadConfig) {
        isLoaded = true
        loadedConfig = config
    }

    override suspend fun unload() {
        isLoaded = false
        loadedConfig = null
    }

    override fun generate(prompt: String, params: GenerationParams): Flow<String> = flow {
        check(isLoaded) { "Model not loaded" }
        val words = "[mock] echo: $prompt".split(" ").take(params.maxTokens)
        for (w in words) {
            if (tokenDelayMs > 0) delay(tokenDelayMs)
            emit("$w ")
        }
    }

    override fun generateWithAudio(
        messages: List<ChatMessage>,
        audioWavBytes: ByteArray,
        params: GenerationParams,
    ): Flow<String> {
        if (!audioCapable) return super.generateWithAudio(messages, audioWavBytes, params)
        return generateMultimodal(messages, emptyList(), audioWavBytes, params)
    }

    override fun generateMultimodal(
        messages: List<ChatMessage>,
        images: List<MultimodalImageInput>,
        audioWavBytes: ByteArray?,
        params: GenerationParams,
    ): Flow<String> {
        if (images.isNotEmpty() && !visionCapable) {
            return super.generateMultimodal(messages, images, audioWavBytes, params)
        }
        if (audioWavBytes != null && !audioCapable) {
            return super.generateMultimodal(messages, images, audioWavBytes, params)
        }
        return flow {
            check(isLoaded) { "Model not loaded" }
            val userText = messages.lastOrNull { it.role == "user" }?.content.orEmpty()
            val tag = buildString {
                if (images.isNotEmpty()) append("[mock-vision ${images.size}frames] ")
                if (audioWavBytes != null) append("[mock-audio ${audioWavBytes.size}B] ")
            }
            val words = "$tag$userText".trim().split(" ").take(params.maxTokens)
            for (w in words) {
                if (tokenDelayMs > 0) delay(tokenDelayMs)
                emit("$w ")
            }
        }
    }
}

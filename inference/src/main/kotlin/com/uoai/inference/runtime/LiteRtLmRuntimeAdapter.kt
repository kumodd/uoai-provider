package com.uoai.inference.runtime

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.ModelInfo as LiteRtModelInfo
import com.google.ai.edge.litertlm.SamplerConfig
import com.uoai.inference.AcceleratorBackend
import com.uoai.inference.ChatMessage
import com.uoai.inference.InferenceSettings
import com.uoai.inference.ModelCapabilities
import com.uoai.inference.ModelCatalog
import com.uoai.inference.MultimodalImageInput
import com.uoai.inference.RuntimeLoadConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File

/**
 * LiteRT-LM runtime adapter (`litertlm-android` 0.19.1) for Gemma 4 & compact Qwen `.litertlm` bundles.
 * Supports CPU (XNNPACK), GPU (ML Drift), NPU backends, multi-turn conversation templating, and
 * native multimodal text, vision/image, audio, and verified Gemma 4 video frame understanding.
 */
class LiteRtLmRuntimeAdapter(context: Context) : InferenceRuntime {
    private data class ProbedBundleMetadata(
        val text: Boolean,
        val vision: Boolean,
        val audio: Boolean,
        val video: Boolean,
        val maxContextTokens: Int,
        val isGemma4: Boolean,
        val nativeVerified: Boolean,
    )

    private val appContext = context.applicationContext
    @Volatile private var engine: Engine? = null
    @Volatile override var loadedConfig: RuntimeLoadConfig? = null
        private set
    @Volatile override var supportsAudioInput: Boolean = false
        private set
    @Volatile override var activeCapabilities: ModelCapabilities = ModelCapabilities()
        private set

    override val isLoaded: Boolean get() = engine != null

    override fun inspectCapabilities(modelPath: String): ModelCapabilities {
        val file = File(modelPath)
        val meta = probeBundleMetadata(modelPath)
        return toModelCapabilities(
            fileName = file.name,
            meta = meta,
            visionActive = meta.vision,
            audioActive = meta.audio,
        )
    }

    override suspend fun load(modelPath: String, config: RuntimeLoadConfig) = withContext(Dispatchers.IO) {
        check(engine == null) { "Model already loaded" }
        val fileName = File(modelPath).name
        val meta = probeBundleMetadata(modelPath)
        val preset = ModelCatalog.findByFileName(fileName)
        val fileEkvCap = Regex("ekv(\\d+)", RegexOption.IGNORE_CASE).find(fileName)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val modelCtxCap = listOfNotNull(
            meta.maxContextTokens.takeIf { it > 0 },
            preset?.maxContextTokens?.takeIf { it > 0 },
            fileEkvCap?.takeIf { it > 0 },
        ).minOrNull() ?: InferenceSettings.MAX_TOKENS_32K

        val safeCtx = config.contextWindowTokens
            .coerceIn(InferenceSettings.MIN_CONTEXT_TOKENS, minOf(InferenceSettings.MAX_TOKENS_32K, modelCtxCap))
        val safeTopK = config.maxTopK.coerceIn(1, InferenceSettings.MAX_TOP_K)
        val candidates = backendCandidates(fileName, config.preferredBackend, preset?.recommendedBackend)

        var lastError: Throwable? = null
        for ((accType, backend) in candidates) {
            val audioCandidates: List<Backend?> = if (!meta.audio) {
                listOf(null)
            } else if (accType == AcceleratorBackend.GPU) {
                // Gemma 4 .litertlm runs its Conformer audio encoder on CPU by default; fall back to GPU or text-only.
                listOf(Backend.CPU(), Backend.GPU(), null)
            } else {
                listOf(Backend.CPU(), null)
            }

            val visionCandidates: List<Backend?> = if (!meta.vision) {
                listOf(null)
            } else if (accType == AcceleratorBackend.GPU) {
                listOf(Backend.GPU(), Backend.CPU(), null)
            } else {
                listOf(Backend.CPU(), Backend.GPU(), null)
            }

            val maxImgs = when {
                meta.video -> 8
                meta.vision -> 4
                else -> null
            }

            for (visionBackend in visionCandidates) {
                for (audioBackend in audioCandidates) {
                    var candidateEngine: Engine? = null
                    try {
                        val cfg = EngineConfig(
                            modelPath = modelPath,
                            backend = backend,
                            visionBackend = visionBackend,
                            audioBackend = audioBackend,
                            maxNumTokens = safeCtx,
                            maxNumImages = if (visionBackend != null) maxImgs else null,
                            cacheDir = appContext.cacheDir.absolutePath,
                        )
                        candidateEngine = Engine(cfg)
                        candidateEngine.initialize()
                        engine = candidateEngine
                        val audioOk = audioBackend != null
                        val visionOk = visionBackend != null
                        supportsAudioInput = audioOk
                        activeCapabilities = toModelCapabilities(
                            fileName = fileName,
                            meta = meta,
                            visionActive = visionOk,
                            audioActive = audioOk,
                        )
                        loadedConfig = config.copy(
                            contextWindowTokens = safeCtx,
                            maxTopK = safeTopK,
                            preferredBackend = accType,
                        )
                        Log.i(
                            TAG,
                            "Loaded $fileName on $accType (vision=${visionBackend?.name ?: "none"}, audio=${audioBackend?.name ?: "none"}, video=${activeCapabilities.video}, ctx=$safeCtx)",
                        )
                        return@withContext
                    } catch (e: Throwable) {
                        runCatching { candidateEngine?.close() }
                        Log.w(
                            TAG,
                            "Init failed for $fileName on $accType (vision=${visionBackend?.name ?: "none"}, audio=${audioBackend?.name ?: "none"}): ${e.message}",
                        )
                        lastError = e
                    }
                }
            }
        }
        engine = null
        loadedConfig = null
        supportsAudioInput = false
        activeCapabilities = ModelCapabilities()
        val hint = if (safeCtx > 4096) {
            " High context ($safeCtx) or model size may exceed device RAM."
        } else {
            ""
        }
        throw IllegalStateException("${lastError?.message ?: "LiteRT-LM load failed"}$hint", lastError)
    }

    private fun probeBundleMetadata(modelPath: String): ProbedBundleMetadata {
        val fileName = File(modelPath).name
        val preset = ModelCatalog.findByFileName(fileName)
        val isGemma4 = ModelCatalog.inferModelId(fileName).startsWith("gemma-4") ||
            fileName.contains("gemma-4", ignoreCase = true) ||
            fileName.contains("gemma4", ignoreCase = true)

        val nativeMeta = runCatching {
            LiteRtModelInfo.from(modelPath).use { info ->
                val mod = info.inputModalities()
                ProbedBundleMetadata(
                    text = mod.text,
                    vision = mod.vision,
                    audio = mod.audio,
                    video = mod.video,
                    maxContextTokens = info.maxContextTokens(),
                    isGemma4 = isGemma4,
                    nativeVerified = true,
                )
            }
        }.getOrNull()

        if (nativeMeta != null) return nativeMeta

        val lower = fileName.lowercase()
        val fallbackAudio = preset?.supportsAudioInput ?: (lower.contains("gemma-4-e2b") || lower.contains("gemma-4-e4b"))
        return ProbedBundleMetadata(
            text = true,
            vision = false,
            audio = fallbackAudio,
            video = false,
            maxContextTokens = preset?.maxContextTokens ?: InferenceSettings.MAX_TOKENS_32K,
            isGemma4 = isGemma4,
            nativeVerified = false,
        )
    }

    private fun toModelCapabilities(
        fileName: String,
        meta: ProbedBundleMetadata,
        visionActive: Boolean,
        audioActive: Boolean,
    ): ModelCapabilities {
        val modelLabel = fileName.substringBeforeLast('.')
        // Video analysis strictly requires a Gemma 4 bundle whose native metadata verifies VIDEO + VISION support.
        val videoAllowed = meta.isGemma4 && visionActive && meta.video && meta.nativeVerified
        val videoReason = when {
            videoAllowed -> null
            !meta.isGemma4 -> "Video analysis is restricted to compatible Gemma 4 models ($modelLabel is not a Gemma 4 multimodal bundle)."
            !meta.nativeVerified -> "Could not verify native Gemma 4 video capability metadata for $modelLabel."
            !meta.video -> "This Gemma 4 build ($modelLabel) does not declare native video modality support."
            !visionActive -> "Vision encoder could not be initialized on this device for $modelLabel."
            else -> "Video analysis unavailable for $modelLabel."
        }
        val visionReason = when {
            visionActive -> null
            !meta.vision -> "$modelLabel is a text-focused model without a vision encoder."
            else -> "Vision encoder could not be initialized for $modelLabel."
        }
        val audioReason = when {
            audioActive -> null
            !meta.audio -> "$modelLabel has no native audio encoder. Use Local ASR transcription or load Gemma 4 E2B/E4B."
            else -> "Audio encoder could not be initialized for $modelLabel."
        }
        return ModelCapabilities(
            text = meta.text,
            documentContext = true,
            vision = visionActive,
            audio = audioActive,
            video = videoAllowed,
            isGemma4 = meta.isGemma4,
            maxVisionFrames = if (videoAllowed) 8 else if (visionActive) 4 else 0,
            nativeMetadataVerified = meta.nativeVerified,
            videoUnsupportedReason = videoReason,
            visionUnsupportedReason = visionReason,
            audioUnsupportedReason = audioReason,
        )
    }

    private fun backendCandidates(
        fileName: String,
        preferred: AcceleratorBackend,
        presetRecommended: AcceleratorBackend? = null,
    ): List<Pair<AcceleratorBackend, Backend>> {
        val npuLibDir = appContext.applicationInfo.nativeLibraryDir
        fun toBackend(b: AcceleratorBackend): Backend = when (b) {
            AcceleratorBackend.CPU -> Backend.CPU()
            AcceleratorBackend.GPU -> Backend.GPU()
            AcceleratorBackend.NPU -> Backend.NPU(npuLibDir)
            AcceleratorBackend.AUTO -> Backend.GPU()
        }

        if (preferred != AcceleratorBackend.AUTO) {
            return listOf(preferred to toBackend(preferred))
        }
        val lower = fileName.lowercase()
        val isNpuBuild = lower.contains("tensor") || lower.contains("qualcomm") ||
            lower.contains("qcs") || lower.contains("npu") || lower.contains("mediatek")
        val order = when {
            isNpuBuild -> listOf(AcceleratorBackend.NPU, AcceleratorBackend.GPU, AcceleratorBackend.CPU)
            presetRecommended == AcceleratorBackend.CPU -> listOf(AcceleratorBackend.CPU, AcceleratorBackend.GPU)
            else -> listOf(AcceleratorBackend.GPU, AcceleratorBackend.CPU)
        }
        return order.map { it to toBackend(it) }
    }

    override suspend fun unload() = withContext(Dispatchers.IO) {
        runCatching { engine?.close() }
        engine = null
        loadedConfig = null
        supportsAudioInput = false
        activeCapabilities = ModelCapabilities()
    }

    override fun generate(prompt: String, params: GenerationParams): Flow<String> =
        generateMessages(listOf(ChatMessage("user", prompt)), params)

    override fun generateMessages(messages: List<ChatMessage>, params: GenerationParams): Flow<String> =
        streamConversation(messages = messages, images = emptyList(), audioWavBytes = null, params = params)

    override fun generateWithAudio(
        messages: List<ChatMessage>,
        audioWavBytes: ByteArray,
        params: GenerationParams,
    ): Flow<String> = streamConversation(messages = messages, images = emptyList(), audioWavBytes = audioWavBytes, params = params)

    override fun generateMultimodal(
        messages: List<ChatMessage>,
        images: List<MultimodalImageInput>,
        audioWavBytes: ByteArray?,
        params: GenerationParams,
    ): Flow<String> = streamConversation(
        messages = messages,
        images = images,
        audioWavBytes = audioWavBytes,
        params = params,
    )

    private fun streamConversation(
        messages: List<ChatMessage>,
        images: List<MultimodalImageInput>,
        audioWavBytes: ByteArray?,
        params: GenerationParams,
    ): Flow<String> = flow {
        val activeEngine = checkNotNull(engine) { "Model not loaded" }
        val caps = activeCapabilities
        if (images.isNotEmpty() && !caps.vision) {
            throw UnsupportedOperationException(
                caps.visionUnsupportedReason
                    ?: "Loaded model does not have an active vision encoder.",
            )
        }
        if (audioWavBytes != null && !caps.audio) {
            throw UnsupportedOperationException(
                caps.audioUnsupportedReason
                    ?: "Loaded model has no active audio encoder. Load a multimodal Gemma 4 E2B/E4B (.litertlm) model.",
            )
        }

        val systemText = messages.filter { it.role == "system" }
            .joinToString("\n\n") { it.content }
            .takeIf { it.isNotBlank() }

        val dialogMessages = messages.filter { it.role != "system" }
        val lastIdx = dialogMessages.indexOfLast { it.role == "user" }
        val historyMessages = if (lastIdx > 0) {
            dialogMessages.subList(0, lastIdx).mapNotNull { m ->
                when (m.role) {
                    "user" -> Message.user(m.content)
                    "assistant" -> Message.model(m.content)
                    else -> null
                }
            }
        } else {
            emptyList()
        }
        val lastUserText = if (lastIdx >= 0) dialogMessages[lastIdx].content else dialogMessages.lastOrNull()?.content ?: ""

        val maxTopK = loadedConfig?.maxTopK ?: InferenceSettings.MAX_TOP_K
        val safeTopK = (params.topK ?: 40).coerceIn(1, maxTopK)
        val safeTopP = (params.topP ?: 0.95f).coerceIn(0.05f, 1.0f).toDouble()
        val safeTemp = params.temperature.coerceIn(0f, 2f).toDouble()
        val safeMaxTokens = params.maxTokens.coerceIn(1, InferenceSettings.MAX_TOKENS_32K)

        val convConfig = ConversationConfig(
            systemInstruction = systemText?.let { Contents.of(it) },
            initialMessages = historyMessages,
            samplerConfig = SamplerConfig(topK = safeTopK, topP = safeTopP, temperature = safeTemp),
            automaticToolCalling = false,
            maxOutputToken = safeMaxTokens,
        )

        val conversation = activeEngine.createConversation(convConfig)
        try {
            val stream = if (images.isNotEmpty() || audioWavBytes != null) {
                val parts = buildList<Content> {
                    images.forEach { img ->
                        if (!img.label.isNullOrBlank()) {
                            add(Content.Text(img.label))
                        }
                        add(Content.ImageBytes(img.bytes))
                    }
                    if (audioWavBytes != null) {
                        add(Content.AudioBytes(audioWavBytes))
                    }
                    if (lastUserText.isNotBlank()) {
                        add(Content.Text(lastUserText))
                    }
                }
                conversation.sendMessageAsync(Contents.of(parts))
            } else {
                conversation.sendMessageAsync(lastUserText)
            }
            stream.collect { msg ->
                val chunk = msg.contents.contents
                    .filterIsInstance<Content.Text>()
                    .joinToString("") { it.text }
                if (chunk.isNotEmpty()) emit(chunk)
            }
        } finally {
            runCatching { conversation.cancelProcess() }
            runCatching { conversation.close() }
        }
    }.flowOn(Dispatchers.IO)

    private companion object {
        const val TAG = "UOAI-LiteRtLm"
    }
}


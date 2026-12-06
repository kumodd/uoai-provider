package com.uoai.provider.presentation

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.uoai.asr.AsrSettingsRepository
import com.uoai.asr.audio.ChunkedAudioConfig
import com.uoai.asr.audio.LiveAudioChunker
import com.uoai.asr.audio.OrderedChunkProcessor
import com.uoai.asr.audio.TranscriptContinuity
import com.uoai.asr.engines.SpeechEngineProvider
import com.uoai.asr.engines.SpeechEngineRegistry
import com.uoai.asr.runtime.TranscriptSanitizer
import com.uoai.core.common.DispatcherProvider
import com.uoai.core.database.ChatDao
import com.uoai.core.database.ChatMessageEntity
import com.uoai.core.database.ChatSessionEntity
import com.uoai.inference.ChatMessage
import com.uoai.inference.InferenceEngine
import com.uoai.inference.InferenceRequest
import com.uoai.inference.InferenceSettings
import com.uoai.inference.InferenceSettingsRepository
import com.uoai.inference.ModelCapabilities
import com.uoai.inference.ModelManager
import com.uoai.inference.ModelState
import com.uoai.inference.MultimodalImageInput
import com.uoai.inference.runtime.GenerationParams
import com.uoai.provider.chat.AudioRecordPhase
import com.uoai.provider.chat.ChatAttachmentKind
import com.uoai.provider.chat.ChatAttachmentProcessor
import com.uoai.provider.chat.ChatAudioRecorder
import com.uoai.provider.chat.ChatPendingAttachment
import com.uoai.provider.chat.ChatPersistedAttachment
import com.uoai.provider.chat.ChatRecorderUiState
import com.uoai.provider.chat.ChatTtsCandidate
import com.uoai.provider.chat.ChatTtsPromptState
import com.uoai.provider.chat.ChatUiMessage
import com.uoai.provider.chat.ChatUiSession
import com.uoai.provider.chat.ChatUiState
import com.uoai.provider.chat.RecordedAudioCapture
import com.uoai.tts.TtsEngine
import com.uoai.tts.TtsModelCatalog
import com.uoai.tts.TtsModelLifecycleState
import com.uoai.tts.TtsModelManager
import com.uoai.tts.TtsSynthesisRequest
import com.uoai.tts.audio.TtsAudioPlayer
import com.uoai.tts.audio.TtsAudioUtils
import com.uoai.tts.audio.TtsPlaybackState
import com.uoai.tts.hardware.CompatibilityStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import javax.inject.Inject

private data class ChatLocalControls(
    val selectedSessionId: String? = null,
    val draftSession: ChatUiSession = ChatUiSession(
        id = UUID.randomUUID().toString(),
        title = "New Chat",
        systemPrompt = "You are a helpful, accurate, concise offline AI assistant.",
        createdAt = System.currentTimeMillis(),
        updatedAt = System.currentTimeMillis(),
    ),
    val composerText: String = "",
    val pendingAttachments: List<ChatPendingAttachment> = emptyList(),
    val streamingMessage: ChatUiMessage? = null,
    val isGenerating: Boolean = false,
    val maxTokensOverride: Int? = null,
    val temperatureOverride: Float? = null,
    val recorder: ChatRecorderUiState = ChatRecorderUiState(),
    val synthesizingTtsMessageId: String? = null,
    val ttsError: String? = null,
    val ttsPrompt: ChatTtsPromptState? = null,
    val searchQuery: String = "",
    val chatError: String? = null,
    val infoMessage: String? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ChatViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val chatDao: ChatDao,
    private val modelManager: ModelManager,
    private val inferenceEngine: InferenceEngine,
    private val inferenceSettingsRepo: InferenceSettingsRepository,
    private val speechEngineRegistry: SpeechEngineRegistry,
    private val asrSettingsRepo: AsrSettingsRepository,
    private val ttsModelManager: TtsModelManager,
    private val ttsEngine: TtsEngine,
    private val audioPlayer: TtsAudioPlayer,
    private val audioRecorder: ChatAudioRecorder,
    private val attachmentProcessor: ChatAttachmentProcessor,
    private val dispatchers: DispatcherProvider,
) : ViewModel() {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val local = MutableStateFlow(ChatLocalControls())

    private var generateJob: Job? = null
    private var activeGenRequestId: String? = null
    private var ttsJob: Job? = null
    private var lastCapture: RecordedAudioCapture? = null
    private val ttsAudioCache = LinkedHashMap<String, Pair<FloatArray, Int>>(8, 0.75f, true)

    private val sessionsFlow = chatDao.observeSessions().map { rows ->
        rows.map { r ->
            ChatUiSession(
                id = r.id,
                title = r.title,
                systemPrompt = r.systemPrompt,
                modelId = r.modelId,
                createdAt = r.createdAt,
                updatedAt = r.updatedAt,
            )
        }
    }

    private val activeMessagesFlow = local
        .map { it.selectedSessionId }
        .flatMapLatest { sid ->
            if (sid == null) flowOf(emptyList())
            else chatDao.observeMessages(sid).map { rows -> rows.map(::toUiMessage) }
        }

    val state: StateFlow<ChatUiState> = combine(
        combine(local, sessionsFlow, activeMessagesFlow) { l, sessions, dbMsgs -> Triple(l, sessions, dbMsgs) },
        combine(modelManager.status, audioPlayer.playbackState) { m, play -> m to play },
        combine(audioRecorder.elapsedMs, audioRecorder.amplitude) { ms, amp -> ms to amp },
    ) { (l, sessions, dbMsgs), (modelSt, playback), (recMs, recAmp) ->
        val resolvedSession = sessions.firstOrNull { it.id == l.selectedSessionId } ?: l.draftSession
        val streaming = l.streamingMessage
        val displayMsgs = if (streaming != null && streaming.sessionId == resolvedSession.id && dbMsgs.none { it.id == streaming.id }) {
            dbMsgs + streaming
        } else {
            dbMsgs
        }
        val filteredSessions = if (l.searchQuery.isBlank()) {
            sessions
        } else {
            val q = l.searchQuery.trim()
            sessions.filter { it.title.contains(q, ignoreCase = true) }
        }
        val effectiveRecorder = if (l.recorder.phase == AudioRecordPhase.RECORDING || l.recorder.phase == AudioRecordPhase.PAUSED) {
            l.recorder.copy(
                elapsedMs = recMs,
                amplitude = recAmp,
                isPlayingPreview = playback.activeId == RECORDER_PREVIEW_ID && playback.isPlaying,
            )
        } else {
            l.recorder.copy(
                isPlayingPreview = playback.activeId == RECORDER_PREVIEW_ID && playback.isPlaying,
            )
        }

        ChatUiState(
            sessions = filteredSessions,
            activeSession = resolvedSession,
            messages = displayMsgs,
            composerText = l.composerText,
            pendingAttachments = l.pendingAttachments,
            isGenerating = l.isGenerating,
            activeCapabilities = modelSt.capabilities,
            maxTokensOverride = l.maxTokensOverride,
            temperatureOverride = l.temperatureOverride,
            recorder = effectiveRecorder,
            ttsPlayback = if (playback.activeId == RECORDER_PREVIEW_ID) TtsPlaybackState() else playback,
            synthesizingTtsMessageId = l.synthesizingTtsMessageId,
            ttsError = l.ttsError,
            ttsPrompt = l.ttsPrompt,
            searchQuery = l.searchQuery,
            chatError = l.chatError,
            infoMessage = l.infoMessage,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ChatUiState())

    init {
        viewModelScope.launch {
            chatDao.observeSessions().collect { list ->
                val cur = local.value
                if (cur.selectedSessionId == null && list.isNotEmpty()) {
                    local.update { it.copy(selectedSessionId = list.first().id) }
                } else if (cur.selectedSessionId != null && list.none { it.id == cur.selectedSessionId }) {
                    local.update { it.copy(selectedSessionId = list.firstOrNull()?.id) }
                }
            }
        }
    }

    // ---- Session & Prompt Controls ----

    fun updateComposerText(text: String) {
        local.update { it.copy(composerText = text, chatError = null) }
    }

    fun updateSearchQuery(query: String) {
        local.update { it.copy(searchQuery = query) }
    }

    fun updateGenerationOverrides(maxTokens: Int?, temperature: Float?) {
        local.update { it.copy(maxTokensOverride = maxTokens, temperatureOverride = temperature) }
    }

    fun updateSystemPrompt(prompt: String) {
        val clean = prompt.trim()
        val sid = local.value.selectedSessionId
        if (sid == null) {
            local.update { it.copy(draftSession = it.draftSession.copy(systemPrompt = clean)) }
            return
        }
        viewModelScope.launch(dispatchers.io) {
            val cur = state.value.activeSession ?: return@launch
            chatDao.upsertSession(
                ChatSessionEntity(
                    id = cur.id,
                    title = cur.title,
                    systemPrompt = clean,
                    modelId = cur.modelId,
                    createdAt = cur.createdAt,
                    updatedAt = System.currentTimeMillis(),
                ),
            )
        }
    }

    fun createNewChat() {
        stopGeneration()
        closeRecorder()
        local.update {
            it.copy(
                selectedSessionId = null,
                draftSession = ChatUiSession(
                    id = UUID.randomUUID().toString(),
                    title = "New Chat",
                    systemPrompt = "You are a helpful, accurate, concise offline AI assistant.",
                    createdAt = System.currentTimeMillis(),
                    updatedAt = System.currentTimeMillis(),
                ),
                composerText = "",
                pendingAttachments = emptyList(),
                streamingMessage = null,
                chatError = null,
                infoMessage = null,
            )
        }
    }

    fun selectChat(sessionId: String) {
        if (local.value.selectedSessionId == sessionId) return
        stopGeneration()
        local.update {
            it.copy(
                selectedSessionId = sessionId,
                pendingAttachments = emptyList(),
                streamingMessage = null,
                chatError = null,
            )
        }
    }

    fun renameChat(sessionId: String, newTitle: String) {
        val clean = newTitle.trim().take(80)
        if (clean.isBlank()) return
        viewModelScope.launch(dispatchers.io) {
            chatDao.renameSession(sessionId, clean, System.currentTimeMillis())
        }
    }

    fun deleteChat(sessionId: String) {
        viewModelScope.launch(dispatchers.io) {
            val msgs = chatDao.messagesForSession(sessionId)
            msgs.forEach { m ->
                attachmentProcessor.deleteAttachmentFiles(decodeAttachments(m.attachmentsJson))
            }
            chatDao.deleteSession(sessionId)
            if (local.value.selectedSessionId == sessionId) {
                local.update { it.copy(selectedSessionId = null) }
            }
        }
    }

    fun clearCurrentChat() {
        val sid = local.value.selectedSessionId ?: run {
            local.update { it.copy(composerText = "", pendingAttachments = emptyList(), chatError = null) }
            return
        }
        stopGeneration()
        viewModelScope.launch(dispatchers.io) {
            val msgs = chatDao.messagesForSession(sid)
            msgs.forEach { m ->
                attachmentProcessor.deleteAttachmentFiles(decodeAttachments(m.attachmentsJson))
            }
            chatDao.clearMessages(sid)
            local.update { it.copy(streamingMessage = null, chatError = null) }
        }
    }

    fun dismissError() {
        local.update { it.copy(chatError = null, infoMessage = null, ttsError = null) }
    }

    // ---- Attachment Pickers & Drag-and-Drop ----

    fun handleDroppedUris(uris: List<Uri>) {
        uris.forEach { uri ->
            when (attachmentProcessor.inferKind(uri)) {
                ChatAttachmentKind.DOCUMENT -> attachDocument(uri)
                ChatAttachmentKind.IMAGE -> attachImage(uri)
                ChatAttachmentKind.AUDIO -> attachAudioFile(uri)
                ChatAttachmentKind.VIDEO -> attachVideo(uri)
            }
        }
    }

    fun attachDocument(uri: Uri) = processAttachmentAsync(ChatAttachmentKind.DOCUMENT, uri) { caps, onProg ->
        attachmentProcessor.processDocument(uri, caps, onProg)
    }

    fun attachImage(uri: Uri) {
        val caps = modelManager.status.value.capabilities
        if (!caps.vision) {
            local.update {
                it.copy(
                    chatError = caps.visionUnsupportedReason
                        ?: "Current model does not support image input. Switch to a vision-capable Gemma 4 model.",
                )
            }
            return
        }
        processAttachmentAsync(ChatAttachmentKind.IMAGE, uri) { curCaps, onProg ->
            attachmentProcessor.processImage(uri, curCaps, onProg)
        }
    }

    fun attachAudioFile(uri: Uri) = processAttachmentAsync(ChatAttachmentKind.AUDIO, uri) { curCaps, onProg ->
        attachmentProcessor.processAudioFile(uri, curCaps, onProg)
    }

    fun attachVideo(uri: Uri) {
        val caps = modelManager.status.value.capabilities
        if (!caps.video) {
            local.update {
                it.copy(
                    chatError = caps.videoUnsupportedReason
                        ?: "Video understanding is restricted to Gemma 4 models with verified native video and vision capabilities.",
                )
            }
            return
        }
        processAttachmentAsync(ChatAttachmentKind.VIDEO, uri) { curCaps, onProg ->
            attachmentProcessor.processVideo(uri, curCaps, onProg)
        }
    }

    private fun processAttachmentAsync(
        kind: ChatAttachmentKind,
        uri: Uri,
        block: suspend (ModelCapabilities, (Float) -> Unit) -> ChatPendingAttachment,
    ) {
        val placeholderId = UUID.randomUUID().toString()
        val caps = modelManager.status.value.capabilities
        val placeholder = ChatPendingAttachment(
            persisted = ChatPersistedAttachment(
                id = placeholderId,
                kind = kind,
                displayName = "Processing ${kind.label.lowercase()}…",
                mimeType = context.contentResolver.getType(uri) ?: "",
                sizeBytes = 0L,
                summaryLine = "Preparing…",
            ),
            isProcessing = true,
            progress = 0.08f,
        )
        local.update { it.copy(pendingAttachments = it.pendingAttachments + placeholder, chatError = null) }

        viewModelScope.launch {
            try {
                val result = block(caps) { frac ->
                    local.update { st ->
                        st.copy(
                            pendingAttachments = st.pendingAttachments.map { att ->
                                if (att.id == placeholderId) att.copy(progress = frac) else att
                            },
                        )
                    }
                }
                local.update { st ->
                    st.copy(
                        pendingAttachments = st.pendingAttachments.map { att ->
                            if (att.id == placeholderId) result else att
                        },
                    )
                }
            } catch (e: Throwable) {
                local.update { st ->
                    st.copy(
                        pendingAttachments = st.pendingAttachments.filterNot { it.id == placeholderId },
                        chatError = e.message ?: "Failed to attach ${kind.label.lowercase()}",
                    )
                }
            }
        }
    }

    fun removeAttachment(attachmentId: String) {
        val removed = local.value.pendingAttachments.firstOrNull { it.id == attachmentId }
        local.update { st -> st.copy(pendingAttachments = st.pendingAttachments.filterNot { it.id == attachmentId }) }
        removed?.let {
            viewModelScope.launch(dispatchers.io) {
                attachmentProcessor.deleteAttachmentFiles(listOf(it.persisted))
            }
        }
    }

    fun transcribeAudioAttachment(attachmentId: String) {
        val att = local.value.pendingAttachments.firstOrNull { it.id == attachmentId } ?: return
        val pcm = att.audioPcm16k ?: return
        viewModelScope.launch {
            local.update { st ->
                st.copy(
                    pendingAttachments = st.pendingAttachments.map {
                        if (it.id == attachmentId) it.copy(isProcessing = true, progress = 0.4f) else it
                    },
                    chatError = null,
                )
            }
            try {
                val (transcript, engineName) = withContext(dispatchers.io) {
                    transcribePcmWithBestOfflineEngine(pcm, att.audioWavBytes)
                }
                local.update { st ->
                    st.copy(
                        pendingAttachments = st.pendingAttachments.map { item ->
                            if (item.id == attachmentId) {
                                item.copy(
                                    isProcessing = false,
                                    progress = 1f,
                                    audioTranscript = transcript,
                                    persisted = item.persisted.copy(
                                        transcriptPreview = transcript,
                                        summaryLine = "Transcribed via $engineName",
                                    ),
                                )
                            } else {
                                item
                            }
                        },
                        composerText = if (st.composerText.isBlank()) transcript else st.composerText,
                    )
                }
            } catch (e: Throwable) {
                local.update { st ->
                    st.copy(
                        pendingAttachments = st.pendingAttachments.map {
                            if (it.id == attachmentId) it.copy(isProcessing = false, progress = 1f) else it
                        },
                        chatError = e.message ?: "Audio transcription failed",
                    )
                }
            }
        }
    }

    // ---- Real-Time Streaming Voice-to-Text Recorder (Start -> Live Stream into Composer -> Finish/Cancel) ----

    @Volatile private var recorderTranscribeJob: Job? = null
    @Volatile private var liveVoiceWarmupJob: Job? = null
    @Volatile private var liveAudioChunker: LiveAudioChunker? = null
    @Volatile private var liveChunkProcessor: OrderedChunkProcessor? = null
    @Volatile private var activeLiveVoiceLlmReqId: String? = null
    @Volatile private var liveVoiceBaseComposerText: String = ""
    private val liveVoiceCommitted = StringBuilder()
    private val liveVoiceCommitLock = Any()
    @Volatile private var liveVoiceError: String? = null

    fun reportUiError(message: String) {
        local.update { it.copy(chatError = message) }
    }

    fun openRecorder() {
        startRecording()
    }

    fun closeRecorder() {
        cancelRecording()
    }

    fun reportMicPermissionDenied() {
        local.update {
            it.copy(
                recorder = ChatRecorderUiState(visible = false),
                chatError = "Microphone permission is required for voice input.",
            )
        }
    }

    fun startRecording() {
        val currentPhase = local.value.recorder.phase
        if (currentPhase == AudioRecordPhase.RECORDING || currentPhase == AudioRecordPhase.TRANSCRIBING) {
            return
        }
        val candidateEngine = selectBestOfflineSpeechEngine()
        val llmState = modelManager.status.value
        val hasAudioLlm = llmState.capabilities.audio &&
            (llmState.state == ModelState.READY || llmState.state == ModelState.GENERATING)
        if (candidateEngine == null && !hasAudioLlm) {
            val msg = if (llmState.state == ModelState.LOADING) {
                "Waiting for ${llmState.model?.name ?: "LLM"} to finish loading before voice input."
            } else {
                "Install an ASR model (Drawer → Speech) or load an audio-capable Gemma 4 model to use voice input."
            }
            local.update { it.copy(recorder = ChatRecorderUiState(visible = false), chatError = msg) }
            return
        }
        if (audioPlayer.playbackState.value.activeId == RECORDER_PREVIEW_ID) {
            audioPlayer.stop()
        }
        recorderTranscribeJob?.cancel()
        recorderTranscribeJob = null
        liveVoiceWarmupJob?.cancel()
        liveVoiceWarmupJob = null
        liveChunkProcessor?.cancelAndPurge()
        liveChunkProcessor = null
        activeLiveVoiceLlmReqId?.let(inferenceEngine::cancel)
        activeLiveVoiceLlmReqId = null
        lastCapture = null

        liveVoiceBaseComposerText = local.value.composerText.trimEnd()
        synchronized(liveVoiceCommitLock) { liveVoiceCommitted.setLength(0) }
        liveVoiceError = null

        val asrLabel = resolveBestAsrLabel()
        val liveConfig = ChunkedAudioConfig(
            sampleRate = ChatAudioRecorder.SAMPLE_RATE,
            minChunkMs = 900L,
            maxChunkMs = 2_800L,
            pauseCommitMs = 380L,
            preRollMs = 220L,
            cutSearchTailMs = 600L,
            speechRmsThreshold = 0.013f,
            minVoicedPeak = 0.030f,
            minVoicedFrames50ms = 2,
        )
        val chunker = LiveAudioChunker(liveConfig)
        liveAudioChunker = chunker

        val engineInitGuard = java.util.concurrent.atomic.AtomicBoolean(candidateEngine?.isInitialized ?: true)
        val warmupJob: Job? = if (candidateEngine != null && !candidateEngine.isInitialized) {
            viewModelScope.launch(dispatchers.io) {
                runCatching {
                    candidateEngine.initialize()
                    engineInitGuard.set(true)
                }.onFailure { err ->
                    liveVoiceError = err.message ?: "Failed to initialize ${candidateEngine.displayName}"
                }
            }
        } else {
            null
        }
        liveVoiceWarmupJob = warmupJob

        val processor = OrderedChunkProcessor(
            scope = viewModelScope,
            dispatcher = dispatchers.io,
            onError = { _, err ->
                android.util.Log.w("UOAI-ChatVoice", "Live ASR chunk error: ${err.message}", err)
                if (liveVoiceError == null) {
                    liveVoiceError = err.message ?: "Live voice transcription failed"
                }
            },
        ) { chunk ->
            warmupJob?.join()
            if (candidateEngine != null && !candidateEngine.isInitialized && !engineInitGuard.get()) {
                candidateEngine.initialize()
                engineInitGuard.set(true)
            }
            transcribeLiveAudioChunk(chunk, candidateEngine)
        }
        liveChunkProcessor = processor

        val ok = audioRecorder.start(
            scope = viewModelScope,
            keepFullCapture = false,
            onFrame = { frame ->
                chunker.appendFrame(frame).emittedChunk?.let { chunk ->
                    processor.enqueue(chunk)
                }
            },
            onMaxDurationReached = {
                finalizeLiveRecording()
            },
            onError = { msg ->
                liveChunkProcessor?.cancelAndPurge()
                liveChunkProcessor = null
                liveAudioChunker = null
                local.update {
                    it.copy(
                        recorder = ChatRecorderUiState(visible = false),
                        chatError = msg,
                    )
                }
            },
        )
        if (ok) {
            local.update {
                it.copy(
                    recorder = ChatRecorderUiState(
                        visible = true,
                        phase = AudioRecordPhase.RECORDING,
                        asrSourceLabel = asrLabel,
                    ),
                    chatError = null,
                )
            }
        } else {
            warmupJob?.cancel()
            processor.cancelAndPurge()
            liveChunkProcessor = null
            liveAudioChunker = null
        }
    }

    fun pauseRecording() {
        if (local.value.recorder.phase != AudioRecordPhase.RECORDING) return
        audioRecorder.pause()
        local.update { it.copy(recorder = it.recorder.copy(phase = AudioRecordPhase.PAUSED)) }
    }

    fun resumeRecording() {
        if (local.value.recorder.phase != AudioRecordPhase.PAUSED) return
        audioRecorder.resume()
        local.update { it.copy(recorder = it.recorder.copy(phase = AudioRecordPhase.RECORDING)) }
    }

    fun stopRecording() {
        val phase = local.value.recorder.phase
        if (phase != AudioRecordPhase.RECORDING && phase != AudioRecordPhase.PAUSED) return
        finalizeLiveRecording()
    }

    private fun finalizeLiveRecording() {
        if (local.value.recorder.phase == AudioRecordPhase.TRANSCRIBING) return
        val label = local.value.recorder.asrSourceLabel.ifBlank { resolveBestAsrLabel() }
        val chunker = liveAudioChunker
        val processor = liveChunkProcessor
        val warmupJob = liveVoiceWarmupJob

        local.update {
            it.copy(
                recorder = it.recorder.copy(
                    visible = true,
                    phase = AudioRecordPhase.TRANSCRIBING,
                    amplitude = 0f,
                    asrSourceLabel = label,
                ),
            )
        }

        recorderTranscribeJob?.cancel()
        recorderTranscribeJob = viewModelScope.launch {
            try {
                audioRecorder.stop()
                chunker?.flushFinalChunk()?.let { finalChunk ->
                    processor?.enqueue(finalChunk)
                }
                warmupJob?.join()
                processor?.finishAndDrain()

                val committedText = synchronized(liveVoiceCommitLock) { liveVoiceCommitted.toString().trim() }
                android.util.Log.i("UOAI-ChatVoice", "Live ASR ($label) finished with ${committedText.length} chars")
                if (committedText.isEmpty()) {
                    local.update {
                        it.copy(
                            composerText = liveVoiceBaseComposerText,
                            recorder = ChatRecorderUiState(visible = false),
                            chatError = liveVoiceError ?: "No speech detected ($label).",
                        )
                    }
                } else {
                    local.update {
                        it.copy(
                            composerText = combineVoiceWithBase(liveVoiceBaseComposerText, committedText, ""),
                            recorder = ChatRecorderUiState(visible = false),
                            chatError = null,
                        )
                    }
                }
            } catch (c: CancellationException) {
                local.update { it.copy(recorder = ChatRecorderUiState(visible = false)) }
                throw c
            } catch (e: Throwable) {
                android.util.Log.w("UOAI-ChatVoice", "Live ASR finalize failed: ${e.message}", e)
                val committedText = synchronized(liveVoiceCommitLock) { liveVoiceCommitted.toString().trim() }
                local.update {
                    it.copy(
                        composerText = if (committedText.isNotEmpty()) {
                            combineVoiceWithBase(liveVoiceBaseComposerText, committedText, "")
                        } else {
                            liveVoiceBaseComposerText
                        },
                        recorder = ChatRecorderUiState(visible = false),
                        chatError = e.message ?: "Speech transcription failed",
                    )
                }
            } finally {
                if (liveChunkProcessor === processor) liveChunkProcessor = null
                if (liveAudioChunker === chunker) liveAudioChunker = null
                liveVoiceWarmupJob = null
                recorderTranscribeJob = null
            }
        }
    }

    private suspend fun transcribeLiveAudioChunk(
        chunk: com.uoai.asr.audio.AudioChunk,
        candidateEngine: SpeechEngineProvider?,
    ) {
        val lang = asrSettingsRepo.settings.value.defaultLanguage
        if (candidateEngine != null) {
            val res = candidateEngine.transcribeFloat(chunk.samples, language = lang)
            val sanitized = TranscriptSanitizer.cleanSegment(res.text, noSpeechProb = 0f)
            commitLiveVoiceSegment(sanitized)
            return
        }

        val llmState = modelManager.status.value
        if (!llmState.capabilities.audio || (llmState.state != ModelState.READY && llmState.state != ModelState.GENERATING)) {
            return
        }
        val wavBytes = TtsAudioUtils.encodeWavPcm16(chunk.samples, chunk.sampleRate)
        val reqId = "chat-live-asr-${UUID.randomUUID()}"
        activeLiveVoiceLlmReqId = reqId
        val priorTail = synchronized(liveVoiceCommitLock) {
            liveVoiceCommitted.toString().trim().takeLast(90).takeIf { it.isNotEmpty() }
        }
        val userPrompt = if (priorTail != null) {
            "Previous words (do not repeat): \"$priorTail\". Transcribe only new spoken words verbatim; output nothing if silence."
        } else {
            "Transcribe ONLY the spoken words verbatim without commentary; output nothing if silence."
        }
        val sb = StringBuilder()
        var lastPartialUpdateMs = 0L
        try {
            inferenceEngine.stream(
                InferenceRequest(
                    requestId = reqId,
                    clientId = "dashboard_chats",
                    modelId = llmState.model?.id ?: "gemma-4",
                    messages = listOf(ChatMessage("user", userPrompt)),
                    params = GenerationParams(temperature = 0.1f, maxTokens = 256),
                    audioWavBytes = wavBytes,
                ),
            ).collect { token ->
                sb.append(token)
                val now = System.currentTimeMillis()
                if (now - lastPartialUpdateMs >= 45L) {
                    lastPartialUpdateMs = now
                    val livePartial = TranscriptSanitizer.cleanSegment(sb.toString(), noSpeechProb = 0f)
                    if (livePartial.isNotEmpty()) {
                        publishLiveVoiceDraft(livePartial)
                    }
                }
            }
            val cleaned = TranscriptSanitizer.cleanSegment(sb.toString(), noSpeechProb = 0f)
            commitLiveVoiceSegment(cleaned)
        } finally {
            if (activeLiveVoiceLlmReqId == reqId) activeLiveVoiceLlmReqId = null
        }
    }

    private fun commitLiveVoiceSegment(rawSegment: String) {
        val cleaned = rawSegment.trim()
        if (cleaned.isEmpty()) {
            publishLiveVoiceDraft("")
            return
        }
        val snapshotCommitted = synchronized(liveVoiceCommitLock) {
            val prev = liveVoiceCommitted.toString()
            val deduped = TranscriptContinuity.prepareForAppend(prev, cleaned)
            if (deduped.isNotEmpty()) {
                if (liveVoiceCommitted.isNotEmpty()) liveVoiceCommitted.append(' ')
                liveVoiceCommitted.append(deduped)
            }
            liveVoiceCommitted.toString()
        }
        local.update { st ->
            st.copy(
                composerText = combineVoiceWithBase(liveVoiceBaseComposerText, snapshotCommitted, ""),
            )
        }
    }

    private fun publishLiveVoiceDraft(partialText: String) {
        val committed = synchronized(liveVoiceCommitLock) { liveVoiceCommitted.toString() }
        val partialClean = TranscriptContinuity.prepareForAppend(committed, partialText)
        local.update { st ->
            st.copy(
                composerText = combineVoiceWithBase(liveVoiceBaseComposerText, committed, partialClean),
            )
        }
    }

    private fun combineVoiceWithBase(base: String, committed: String, partial: String): String {
        val speech = buildString {
            val c = committed.trim()
            val p = partial.trim()
            if (c.isNotEmpty()) append(c)
            if (p.isNotEmpty()) {
                if (isNotEmpty()) append(' ')
                append(p)
            }
        }
        return when {
            base.isEmpty() -> speech
            speech.isEmpty() -> base
            else -> "$base $speech"
        }
    }

    fun cancelRecording() {
        stopActiveVoiceCaptureInternal(restoreDraft = true)
    }

    fun togglePreviewRecordedAudio() {
        val cap = lastCapture ?: return
        val pb = audioPlayer.playbackState.value
        if (pb.activeId == RECORDER_PREVIEW_ID && pb.isPlaying) {
            audioPlayer.stop()
            return
        }
        viewModelScope.launch(dispatchers.io) {
            audioPlayer.playClip(RECORDER_PREVIEW_ID, cap.pcm16kMono, cap.sampleRateHz)
        }
    }

    fun transcribeRecording() {
        val cap = lastCapture ?: return
        viewModelScope.launch {
            val (text, _) = withContext(dispatchers.io) {
                transcribePcmWithBestOfflineEngine(cap.pcm16kMono, cap.wavBytes)
            }
            commitLiveVoiceSegment(text)
        }
    }

    fun updateTranscribedDraft(text: String) {
        local.update { it.copy(recorder = it.recorder.copy(transcribedText = text)) }
    }

    fun useTranscribedTextInComposer() {
        val transcript = local.value.recorder.transcribedText.trim()
        if (transcript.isBlank()) return
        local.update { st ->
            val combined = if (st.composerText.isBlank()) transcript else "${st.composerText.trimEnd()} $transcript"
            st.copy(composerText = combined, recorder = ChatRecorderUiState(visible = false))
        }
    }

    fun attachRecordedAudioDirectly() {
        val cap = lastCapture ?: return
        val caps = modelManager.status.value.capabilities
        if (!caps.audio) {
            local.update {
                it.copy(
                    recorder = it.recorder.copy(
                        transcribeError = caps.audioUnsupportedReason
                            ?: "Loaded LLM cannot ingest raw audio directly. Use Transcribe or switch to Gemma 4 E2B/E4B.",
                    ),
                )
            }
            return
        }
        val id = UUID.randomUUID().toString()
        val dir = File(context.filesDir, "chat_attachments").apply { mkdirs() }
        val file = File(dir, "${id}_voice_note.wav")
        viewModelScope.launch(dispatchers.io) {
            file.writeBytes(cap.wavBytes)
            val att = ChatPendingAttachment(
                persisted = ChatPersistedAttachment(
                    id = id,
                    kind = ChatAttachmentKind.AUDIO,
                    displayName = "Voice recording (${cap.durationMs / 1000.0}s)",
                    mimeType = "audio/wav",
                    sizeBytes = cap.wavBytes.size.toLong(),
                    localPath = file.absolutePath,
                    durationMs = cap.durationMs,
                    summaryLine = "${cap.durationMs / 1000.0}s WAV · Direct Gemma 4 audio",
                ),
                isProcessing = false,
                progress = 1f,
                audioWavBytes = cap.wavBytes,
                audioPcm16k = cap.pcm16kMono,
            )
            local.update { st -> st.copy(pendingAttachments = st.pendingAttachments + att) }
            closeRecorder()
        }
    }

    // ---- Send, Stop, Regenerate, Edit & Resubmit ----

    fun sendMessage() {
        if (local.value.isGenerating) return
        val text = local.value.composerText.trim()
        val pending = local.value.pendingAttachments
        if (pending.any { it.isProcessing }) {
            local.update { it.copy(chatError = "Please wait for attachments to finish processing.") }
            return
        }
        if (text.isBlank() && pending.isEmpty()) return

        val modelSt = modelManager.status.value
        if (modelSt.state != ModelState.READY) {
            local.update { it.copy(chatError = "Load an LLM model in the header selector or Models tab before chatting.") }
            return
        }

        // Stop any live Mic capture without restoring old draft before clearing composer for send.
        if (local.value.recorder.visible) {
            stopActiveVoiceCaptureInternal(restoreDraft = false)
        }

        // Enforce exact modality rules before sending
        val caps = modelSt.capabilities
        val images = pending.flatMap { it.imageInputs }
        val audioAtt = pending.firstOrNull { it.audioWavBytes != null }
        val videoAtt = pending.firstOrNull { it.kind == ChatAttachmentKind.VIDEO }
        if (videoAtt != null && !caps.video) {
            local.update { it.copy(chatError = caps.videoUnsupportedReason ?: "Video analysis requires a verified Gemma 4 model.") }
            return
        }
        if (images.isNotEmpty() && !caps.vision) {
            local.update { it.copy(chatError = caps.visionUnsupportedReason ?: "Loaded model does not support images.") }
            return
        }
        if (audioAtt != null && !caps.audio && audioAtt.audioTranscript.isNullOrBlank()) {
            local.update {
                it.copy(
                    chatError = caps.audioUnsupportedReason
                        ?: "Audio attachment cannot be sent directly to this model; tap Transcribe first or load Gemma 4 E2B/E4B.",
                )
            }
            return
        }

        val currentSession = state.value.activeSession ?: local.value.draftSession
        val sessionId = currentSession.id
        val userMsgId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val existingMsgs = state.value.messages
        val nextOrder = (existingMsgs.maxOfOrNull { it.orderIndex } ?: -1L) + 1L

        val finalPromptText = buildUserTurnContent(text, pending)
        val persistedAttachments = pending.map { it.persisted }
        val newTitle = if (existingMsgs.isEmpty() && currentSession.title == "New Chat") {
            deriveTitle(text, persistedAttachments)
        } else {
            currentSession.title
        }

        local.update {
            it.copy(
                selectedSessionId = sessionId,
                composerText = "",
                pendingAttachments = emptyList(),
                chatError = null,
            )
        }

        generateJob = viewModelScope.launch {
            withContext(dispatchers.io) {
                chatDao.upsertSession(
                    ChatSessionEntity(
                        id = sessionId,
                        title = newTitle,
                        systemPrompt = currentSession.systemPrompt,
                        modelId = modelSt.model?.id,
                        createdAt = currentSession.createdAt,
                        updatedAt = now,
                    ),
                )
                chatDao.upsertMessage(
                    ChatMessageEntity(
                        id = userMsgId,
                        sessionId = sessionId,
                        role = "user",
                        content = text,
                        attachmentsJson = encodeAttachments(persistedAttachments),
                        orderIndex = nextOrder,
                        createdAt = now,
                    ),
                )
            }

            streamAssistantTurn(
                session = currentSession.copy(title = newTitle, modelId = modelSt.model?.id),
                historyBeforeTurn = existingMsgs,
                userTurnPrompt = finalPromptText,
                userOrderIndex = nextOrder,
                images = images,
                audioWavBytes = audioAtt?.audioWavBytes,
            )
        }
    }

    fun stopGeneration() {
        activeGenRequestId?.let(inferenceEngine::cancel)
        generateJob?.cancel()
    }

    fun regenerateResponse(assistantMessageId: String) {
        if (local.value.isGenerating) return
        val modelSt = modelManager.status.value
        if (modelSt.state != ModelState.READY) {
            local.update { it.copy(chatError = "Load an LLM before regenerating responses.") }
            return
        }
        val session = state.value.activeSession ?: return
        val msgs = state.value.messages
        val targetIdx = msgs.indexOfFirst { it.id == assistantMessageId && it.role == "assistant" }
        if (targetIdx <= 0) return
        val prevUser = msgs.subList(0, targetIdx).lastOrNull { it.role == "user" } ?: return
        val targetOrder = msgs[targetIdx].orderIndex
        val historyBeforeUser = msgs.takeWhile { it.orderIndex < prevUser.orderIndex }

        generateJob = viewModelScope.launch {
            withContext(dispatchers.io) {
                chatDao.deleteMessagesFrom(session.id, targetOrder)
            }
            val (reconstructedPrompt, images, audioWav) = rebuildPersistedTurnInputs(prevUser, modelSt.capabilities)
            streamAssistantTurn(
                session = session,
                historyBeforeTurn = historyBeforeUser,
                userTurnPrompt = reconstructedPrompt,
                userOrderIndex = prevUser.orderIndex,
                images = images,
                audioWavBytes = audioWav,
            )
        }
    }

    fun editAndResubmit(userMessageId: String, newPromptText: String) {
        if (local.value.isGenerating) return
        val clean = newPromptText.trim()
        if (clean.isBlank()) return
        val modelSt = modelManager.status.value
        if (modelSt.state != ModelState.READY) {
            local.update { it.copy(chatError = "Load an LLM before resubmitting.") }
            return
        }
        val session = state.value.activeSession ?: return
        val msgs = state.value.messages
        val targetIdx = msgs.indexOfFirst { it.id == userMessageId && it.role == "user" }
        if (targetIdx < 0) return
        val original = msgs[targetIdx]
        val historyBeforeUser = msgs.subList(0, targetIdx)
        val editedMsg = original.copy(content = clean, isEdited = true, createdAt = System.currentTimeMillis())

        generateJob = viewModelScope.launch {
            withContext(dispatchers.io) {
                chatDao.deleteMessagesFrom(session.id, original.orderIndex)
                chatDao.upsertMessage(
                    ChatMessageEntity(
                        id = editedMsg.id,
                        sessionId = session.id,
                        role = "user",
                        content = editedMsg.content,
                        attachmentsJson = encodeAttachments(editedMsg.attachments),
                        isEdited = true,
                        orderIndex = editedMsg.orderIndex,
                        createdAt = editedMsg.createdAt,
                    ),
                )
            }
            val (reconstructedPrompt, images, audioWav) = rebuildPersistedTurnInputs(editedMsg, modelSt.capabilities)
            streamAssistantTurn(
                session = session,
                historyBeforeTurn = historyBeforeUser,
                userTurnPrompt = reconstructedPrompt,
                userOrderIndex = editedMsg.orderIndex,
                images = images,
                audioWavBytes = audioWav,
            )
        }
    }

    private suspend fun streamAssistantTurn(
        session: ChatUiSession,
        historyBeforeTurn: List<ChatUiMessage>,
        userTurnPrompt: String,
        userOrderIndex: Long,
        images: List<MultimodalImageInput>,
        audioWavBytes: ByteArray?,
    ) {
        val cfg = inferenceSettingsRepo.settings.value
        val activeModel = modelManager.status.value.model
        val ctxWindow = modelManager.status.value.loadedConfig?.contextWindowTokens ?: cfg.contextWindowTokens
        val maxOut = (local.value.maxTokensOverride ?: cfg.maxOutputTokens).coerceIn(64, ctxWindow)
        val temperature = local.value.temperatureOverride ?: cfg.temperature

        val promptMessages = buildContextMessages(
            systemPrompt = session.systemPrompt,
            history = historyBeforeTurn,
            latestUserPrompt = userTurnPrompt,
            contextWindowTokens = ctxWindow,
            reservedOutputTokens = maxOut,
        )

        val assistantMsgId = UUID.randomUUID().toString()
        val reqId = "chat-${UUID.randomUUID()}".also { activeGenRequestId = it }
        val assistantOrder = userOrderIndex + 1L
        val startMs = System.currentTimeMillis()
        var chunks = 0
        val outBuf = StringBuilder()

        var lastUiEmitMs = 0L

        local.update {
            it.copy(
                isGenerating = true,
                chatError = null,
                streamingMessage = ChatUiMessage(
                    id = assistantMsgId,
                    sessionId = session.id,
                    role = "assistant",
                    content = "",
                    createdAt = startMs,
                    modelName = activeModel?.name,
                    isStreaming = true,
                    orderIndex = assistantOrder,
                ),
            )
        }

        try {
            inferenceEngine.stream(
                InferenceRequest(
                    requestId = reqId,
                    clientId = "dashboard_chats",
                    modelId = activeModel?.id ?: "gemma-4",
                    messages = promptMessages,
                    params = GenerationParams(
                        temperature = temperature,
                        maxTokens = maxOut,
                        topP = cfg.topP,
                        topK = cfg.topK,
                    ),
                    audioWavBytes = audioWavBytes,
                    images = images,
                ),
            ).collect { token ->
                outBuf.append(token)
                chunks++
                val now = System.currentTimeMillis()
                // Throttle UI recompositions to ~20 Hz so Markdown layout & touch scrolling stay fluid.
                if (chunks == 1 || now - lastUiEmitMs >= 48L) {
                    lastUiEmitMs = now
                    val elapsed = (now - startMs).coerceAtLeast(1L)
                    val tps = chunks * 1000f / elapsed
                    local.update { st ->
                        st.copy(
                            streamingMessage = st.streamingMessage?.copy(
                                content = outBuf.toString(),
                                elapsedMs = elapsed,
                                tokensPerSec = tps,
                            ),
                        )
                    }
                }
            }
            val finalElapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            val finalTps = if (chunks > 0) chunks * 1000f / finalElapsed else null
            val finalText = outBuf.toString().ifBlank { "(Empty response)" }

            withContext(NonCancellable + dispatchers.io) {
                chatDao.upsertMessage(
                    ChatMessageEntity(
                        id = assistantMsgId,
                        sessionId = session.id,
                        role = "assistant",
                        content = finalText,
                        modelName = activeModel?.name,
                        elapsedMs = finalElapsed,
                        tokensPerSec = finalTps,
                        orderIndex = assistantOrder,
                        createdAt = System.currentTimeMillis(),
                    ),
                )
                chatDao.upsertSession(
                    ChatSessionEntity(
                        id = session.id,
                        title = session.title,
                        systemPrompt = session.systemPrompt,
                        modelId = activeModel?.id,
                        createdAt = session.createdAt,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }
        } catch (_: CancellationException) {
            val partial = outBuf.toString()
            if (partial.isNotBlank()) {
                val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                withContext(NonCancellable + dispatchers.io) {
                    chatDao.upsertMessage(
                        ChatMessageEntity(
                            id = assistantMsgId,
                            sessionId = session.id,
                            role = "assistant",
                            content = partial,
                            modelName = activeModel?.name,
                            elapsedMs = elapsed,
                            tokensPerSec = if (chunks > 0) chunks * 1000f / elapsed else null,
                            orderIndex = assistantOrder,
                            createdAt = System.currentTimeMillis(),
                        ),
                    )
                }
            }
        } catch (e: Throwable) {
            val errMsg = e.message ?: "Generation failed"
            local.update { it.copy(chatError = errMsg) }
            if (outBuf.isNotEmpty()) {
                withContext(NonCancellable + dispatchers.io) {
                    chatDao.upsertMessage(
                        ChatMessageEntity(
                            id = assistantMsgId,
                            sessionId = session.id,
                            role = "assistant",
                            content = outBuf.toString(),
                            modelName = activeModel?.name,
                            orderIndex = assistantOrder,
                            createdAt = System.currentTimeMillis(),
                        ),
                    )
                }
            }
        } finally {
            activeGenRequestId = null
            generateJob = null
            local.update { it.copy(isGenerating = false, streamingMessage = null) }
        }
    }

    // ---- TTS Message Playback + Explicit Load/Confirm Prompt ----

    fun toggleMessageTts(message: ChatUiMessage) {
        val pb = audioPlayer.playbackState.value
        if (pb.activeId == message.id && pb.isPlaying) {
            audioPlayer.pause()
            return
        }
        if (pb.activeId == message.id && pb.isPaused) {
            audioPlayer.resume()
            return
        }
        if (local.value.synthesizingTtsMessageId == message.id) return

        val speakable = markdownToSpeakableText(message.content)
        if (speakable.isBlank()) {
            local.update { it.copy(ttsError = "This response contains no readable text to speak.") }
            return
        }

        val loadedTts = ttsModelManager.status.value.loadedPreset
        if (loadedTts == null) {
            // Never silently load or download a TTS model without explicit user selection & confirmation
            local.update { it.copy(ttsPrompt = buildTtsPrompt(message.id, speakable), ttsError = null) }
            return
        }

        speakMessageWithLoadedModel(message.id, speakable, loadedTts.id)
    }

    fun stopTtsPlayback() {
        ttsEngine.cancel()
        audioPlayer.stop()
        ttsJob?.cancel()
        ttsJob = null
        local.update { it.copy(synthesizingTtsMessageId = null) }
    }

    fun dismissTtsPrompt() {
        local.update { it.copy(ttsPrompt = null) }
    }

    fun confirmAndLoadTtsCandidate(presetId: String) {
        val prompt = local.value.ttsPrompt ?: return
        if (prompt.busyPresetId != null) return
        viewModelScope.launch {
            val isInstalled = ttsModelManager.status.value.isInstalled(presetId)
            local.update {
                it.copy(
                    ttsPrompt = prompt.copy(
                        busyPresetId = presetId,
                        statusText = if (isInstalled) "Loading voice model…" else "Downloading voice model…",
                        downloadProgress = if (isInstalled) null else 0f,
                        error = null,
                    ),
                )
            }
            try {
                val reserveMb = if (modelManager.status.value.state == ModelState.READY) 650L else 0L
                if (!isInstalled) {
                    val progressJob = launch {
                        ttsModelManager.status.collect { st ->
                            local.update { cur ->
                                cur.copy(
                                    ttsPrompt = cur.ttsPrompt?.copy(
                                        downloadProgress = st.downloadProgress,
                                        statusText = when (st.state) {
                                            TtsModelLifecycleState.DOWNLOADING -> "Downloading…"
                                            TtsModelLifecycleState.VERIFYING -> "Verifying SHA-256…"
                                            TtsModelLifecycleState.EXTRACTING -> "Extracting weights…"
                                            TtsModelLifecycleState.LOADING -> "Loading into memory…"
                                            else -> cur.ttsPrompt.statusText
                                        },
                                    ),
                                )
                            }
                        }
                    }
                    try {
                        ttsModelManager.download(
                            presetId = presetId,
                            overrideMemoryGuard = false,
                            concurrentHeavyModelReserveMb = reserveMb,
                        )
                    } finally {
                        progressJob.cancel()
                    }
                }
                local.update { cur ->
                    cur.copy(ttsPrompt = cur.ttsPrompt?.copy(statusText = "Loading voice model…", downloadProgress = null))
                }
                ttsModelManager.load(presetId = presetId, concurrentHeavyModelReserveMb = reserveMb)
                val targetId = prompt.messageId
                val targetText = prompt.messageText
                local.update { it.copy(ttsPrompt = null) }
                speakMessageWithLoadedModel(targetId, targetText, presetId)
            } catch (e: Throwable) {
                local.update { cur ->
                    cur.copy(
                        ttsPrompt = cur.ttsPrompt?.copy(
                            busyPresetId = null,
                            downloadProgress = null,
                            statusText = null,
                            error = e.message ?: "Could not load TTS model",
                        ),
                    )
                }
            }
        }
    }

    private fun speakMessageWithLoadedModel(messageId: String, speakableText: String, presetId: String) {
        ttsEngine.cancel()
        audioPlayer.stop()
        val previousJob = ttsJob
        previousJob?.cancel()

        val cacheKey = "$messageId:$presetId"
        val cached = synchronized(ttsAudioCache) { ttsAudioCache[cacheKey] }
        if (cached != null) {
            local.update { it.copy(synthesizingTtsMessageId = null, ttsError = null) }
            ttsJob = viewModelScope.launch(dispatchers.io) {
                runCatching { previousJob?.join() }
                audioPlayer.playClip(messageId, cached.first, cached.second)
            }
            return
        }

        local.update { it.copy(synthesizingTtsMessageId = messageId, ttsError = null) }
        ttsJob = viewModelScope.launch {
            runCatching { previousJob?.join() }
            val request = TtsSynthesisRequest(
                requestId = "chat-tts-${UUID.randomUUID()}",
                text = speakableText,
                presetId = presetId,
            )
            var startedStream = false
            var completedNormally = false
            var sampleRate = 22_050
            val accumulatedChunks = ArrayList<FloatArray>()
            var accumulatedSamples = 0
            val maxCachedSamples = 24_000 * 180 // cap cached replay PCM per entry (~17 MB max)
            val audioChannel = kotlinx.coroutines.channels.Channel<FloatArray>(capacity = 48)
            var audioWriterJob: Job? = null

            try {
                ttsEngine.synthesizeStream(request).collect { evt ->
                    when (evt) {
                        is com.uoai.tts.TtsStreamEvent.Started -> {
                            sampleRate = evt.sampleRateHz
                        }
                        is com.uoai.tts.TtsStreamEvent.AudioChunk -> {
                            if (evt.samples.isNotEmpty()) {
                                if (!startedStream) {
                                    withContext(dispatchers.io) {
                                        audioPlayer.beginStream(
                                            sampleRateHz = sampleRate,
                                            playbackId = messageId,
                                        )
                                    }
                                    startedStream = true
                                    audioWriterJob = launch(dispatchers.io) {
                                        for (chunk in audioChannel) {
                                            audioPlayer.writeChunk(chunk)
                                        }
                                    }
                                }
                                if (local.value.synthesizingTtsMessageId == messageId) {
                                    local.update { it.copy(synthesizingTtsMessageId = null) }
                                }
                                if (accumulatedSamples + evt.samples.size <= maxCachedSamples) {
                                    accumulatedChunks += evt.samples
                                    accumulatedSamples += evt.samples.size
                                }
                                audioChannel.send(evt.samples)
                            }
                        }
                        is com.uoai.tts.TtsStreamEvent.Completed -> {
                            completedNormally = true
                            audioChannel.close()
                            audioWriterJob?.join()
                            if (accumulatedChunks.isNotEmpty()) {
                                val merged = com.uoai.tts.audio.TtsAudioUtils.mergeChunks(accumulatedChunks)
                                synchronized(ttsAudioCache) {
                                    while (ttsAudioCache.size >= 4) {
                                        val oldest = ttsAudioCache.keys.firstOrNull() ?: break
                                        ttsAudioCache.remove(oldest)
                                    }
                                    ttsAudioCache[cacheKey] = merged to sampleRate
                                }
                            }
                            local.update { it.copy(synthesizingTtsMessageId = null) }
                        }
                        is com.uoai.tts.TtsStreamEvent.Cancelled -> {
                            throw CancellationException("TTS stream cancelled")
                        }
                        is com.uoai.tts.TtsStreamEvent.Error -> {
                            throw evt.error
                        }
                    }
                }
            } catch (c: CancellationException) {
                audioChannel.cancel()
                audioWriterJob?.cancel()
                local.update { it.copy(synthesizingTtsMessageId = null) }
                throw c
            } catch (e: Throwable) {
                audioChannel.cancel()
                audioWriterJob?.cancel()
                local.update {
                    it.copy(
                        synthesizingTtsMessageId = null,
                        ttsError = "Speech playback failed: ${e.message ?: "unknown error"}",
                    )
                }
            } finally {
                audioChannel.close()
                if (completedNormally && startedStream) {
                    withContext(NonCancellable + dispatchers.io) {
                        runCatching { audioWriterJob?.join() }
                        audioPlayer.finishStream()
                    }
                } else {
                    audioWriterJob?.cancel()
                    if (startedStream) {
                        withContext(NonCancellable + dispatchers.io) {
                            audioPlayer.stop()
                        }
                    }
                }
                local.update {
                    if (it.synthesizingTtsMessageId == messageId) it.copy(synthesizingTtsMessageId = null) else it
                }
            }
        }
    }

    private fun buildTtsPrompt(messageId: String, speakableText: String): ChatTtsPromptState {
        val status = ttsModelManager.status.value
        val hw = ttsModelManager.inspectHardware()
        val reserveMb = if (modelManager.status.value.state == ModelState.READY) 650L else 0L
        val availableAfterReserve = (hw.availableSystemRamMb - reserveMb).coerceAtLeast(0L)

        // Prioritize installed local models first, then compact downloadable presets if needed
        val installedCandidates = TtsModelCatalog.PRESETS
            .filter { status.isInstalled(it.id) }
            .mapNotNull { preset ->
                val report = ttsModelManager.evaluateFamily(preset.familyId, reserveMb)
                val cfg = report.configurations.firstOrNull { it.preset.id == preset.id } ?: return@mapNotNull null
                ChatTtsCandidate(
                    preset = preset,
                    isInstalled = true,
                    compatibility = cfg.status,
                    estimatedRamMb = cfg.breakdown.totalRequiredRamMb,
                    reason = cfg.reason,
                )
            }

        val candidates = if (installedCandidates.isNotEmpty()) {
            installedCandidates.sortedBy { it.estimatedRamMb }
        } else {
            listOf("piper_hi_pratham", "piper_en_lessac", "kokoro_v1_0")
                .mapNotNull { famId ->
                    val report = ttsModelManager.evaluateFamily(famId, reserveMb)
                    val recId = report.recommendedPresetId ?: report.configurations.firstOrNull()?.preset?.id
                    val cfg = report.configurations.firstOrNull { it.preset.id == recId } ?: return@mapNotNull null
                    ChatTtsCandidate(
                        preset = cfg.preset,
                        isInstalled = false,
                        compatibility = cfg.status,
                        estimatedRamMb = cfg.breakdown.totalRequiredRamMb,
                        reason = cfg.reason,
                    )
                }
        }

        return ChatTtsPromptState(
            messageId = messageId,
            messageText = speakableText,
            candidates = candidates,
            availableRamMb = availableAfterReserve,
        )
    }

    // ---- Shared Helpers ----

    private fun selectBestOfflineSpeechEngine(): SpeechEngineProvider? {
        val preferred = speechEngineRegistry.get(asrSettingsRepo.settings.value.selectedEngine)
        val installed = speechEngineRegistry.installedEngines()
        return when {
            preferred.isModelInstalled() -> preferred
            installed.firstOrNull { it.isInitialized } != null -> installed.first { it.isInitialized }
            installed.isNotEmpty() -> installed.first()
            else -> null
        }
    }

    private suspend fun transcribePcmWithBestOfflineEngine(
        pcm16k: FloatArray,
        wavBytes: ByteArray?,
    ): Pair<String, String> {
        val lang = asrSettingsRepo.settings.value.defaultLanguage
        val candidateEngine = selectBestOfflineSpeechEngine()

        if (candidateEngine != null) {
            val res = candidateEngine.transcribeFloat(pcm16k, language = lang)
            val txt = TranscriptSanitizer.cleanSegment(res.text, noSpeechProb = 0f)
            if (txt.isEmpty()) throw IllegalStateException("No speech detected in audio.")
            return txt to res.engineDisplayName
        }

        val llmCaps = modelManager.status.value.capabilities
        val llmReady = modelManager.status.value.state == ModelState.READY
        if (llmReady && llmCaps.audio && wavBytes != null) {
            val out = inferenceEngine.generate(
                InferenceRequest(
                    requestId = "chat-asr-${UUID.randomUUID()}",
                    clientId = "dashboard_chats",
                    modelId = modelManager.status.value.model?.id ?: "gemma-4",
                    messages = listOf(ChatMessage("user", "Transcribe the speech in this audio verbatim without adding commentary.")),
                    params = GenerationParams(temperature = 0.1f, maxTokens = 512),
                    audioWavBytes = wavBytes,
                ),
            ).trim()
            if (out.isEmpty()) throw IllegalStateException("No speech transcribed by Gemma 4.")
            return out to (modelManager.status.value.model?.name ?: "Gemma 4 Audio")
        }

        throw IllegalStateException(
            "No offline ASR model is installed (Whisper / Akshar / Shruti) and no audio-capable Gemma 4 model is loaded.",
        )
    }

    private fun resolveBestAsrLabel(): String {
        val preferred = speechEngineRegistry.get(asrSettingsRepo.settings.value.selectedEngine)
        if (preferred.isModelInstalled()) return preferred.displayName
        speechEngineRegistry.installedEngines().firstOrNull()?.let { return it.displayName }
        val modelSt = modelManager.status.value
        if (modelSt.state == ModelState.READY && modelSt.capabilities.audio) {
            return "${modelSt.model?.name ?: "Gemma 4"} Direct Audio"
        }
        return "Install Whisper/Akshar in Models → ASR"
    }

    private fun buildUserTurnContent(userText: String, attachments: List<ChatPendingAttachment>): String = buildString {
        attachments.forEach { att ->
            when (att.kind) {
                ChatAttachmentKind.DOCUMENT -> {
                    val doc = att.extractedDocumentText
                    if (!doc.isNullOrBlank()) {
                        appendLine("[Attached Document: ${att.persisted.displayName}]")
                        appendLine("```")
                        appendLine(doc)
                        appendLine("```")
                    } else if (att.imageInputs.isNotEmpty()) {
                        appendLine("[Attached PDF: ${att.persisted.displayName} (${att.imageInputs.size} page images)]")
                    }
                }
                ChatAttachmentKind.AUDIO -> {
                    val tr = att.audioTranscript
                    if (!tr.isNullOrBlank()) {
                        appendLine("[Audio Transcript (${att.persisted.displayName})]: $tr")
                    }
                }
                ChatAttachmentKind.VIDEO -> {
                    val ts = att.persisted.frameTimestampsSec
                    if (ts.isNotEmpty()) {
                        appendLine("[Video '${att.persisted.displayName}' sampled at timestamps: ${ts.joinToString(", ") { "%.1fs".format(it) }}]")
                    }
                }
                ChatAttachmentKind.IMAGE -> Unit
            }
        }
        if (userText.isNotBlank()) {
            append(userText)
        } else if (attachments.isNotEmpty()) {
            val defaultAsk = when (attachments.first().kind) {
                ChatAttachmentKind.IMAGE -> "Please inspect the attached image(s) and describe key details."
                ChatAttachmentKind.VIDEO -> "Analyze what happens in this video clip across the timestamped frames, noting events, objects, and timestamps."
                ChatAttachmentKind.AUDIO -> "Listen to and analyze this audio clip."
                ChatAttachmentKind.DOCUMENT -> "Summarize and analyze the attached document."
            }
            append(defaultAsk)
        }
    }.trim()

    private suspend fun rebuildPersistedTurnInputs(
        msg: ChatUiMessage,
        caps: ModelCapabilities,
    ): Triple<String, List<MultimodalImageInput>, ByteArray?> = withContext(dispatchers.io) {
        val pendingRecovered = mutableListOf<ChatPendingAttachment>()
        val recoveredImages = mutableListOf<MultimodalImageInput>()
        var recoveredAudio: ByteArray? = null

        msg.attachments.forEach { persisted ->
            val file = File(persisted.localPath)
            if (!file.isFile) return@forEach
            val uri = Uri.fromFile(file)
            runCatching {
                when (persisted.kind) {
                    ChatAttachmentKind.DOCUMENT -> {
                        val processed = attachmentProcessor.processDocument(uri, caps) {}
                        pendingRecovered += processed
                        recoveredImages += processed.imageInputs
                    }
                    ChatAttachmentKind.IMAGE -> if (caps.vision) {
                        val processed = attachmentProcessor.processImage(uri, caps) {}
                        recoveredImages += processed.imageInputs
                    }
                    ChatAttachmentKind.VIDEO -> if (caps.video) {
                        val processed = attachmentProcessor.processVideo(uri, caps) {}
                        pendingRecovered += processed
                        recoveredImages += processed.imageInputs
                    }
                    ChatAttachmentKind.AUDIO -> {
                        val processed = if (caps.audio && recoveredAudio == null) {
                            attachmentProcessor.processAudioFile(uri, caps) {}
                        } else {
                            null
                        }
                        if (processed != null) {
                            recoveredAudio = processed.audioWavBytes
                        }
                        if (!persisted.transcriptPreview.isNullOrBlank()) {
                            pendingRecovered += ChatPendingAttachment(
                                persisted = persisted,
                                audioTranscript = persisted.transcriptPreview,
                            )
                        }
                    }
                }
            }
        }
        val prompt = buildUserTurnContent(msg.content, pendingRecovered)
        Triple(prompt, recoveredImages, recoveredAudio)
    }

    private fun buildContextMessages(
        systemPrompt: String,
        history: List<ChatUiMessage>,
        latestUserPrompt: String,
        contextWindowTokens: Int,
        reservedOutputTokens: Int,
    ): List<ChatMessage> {
        val charBudget = ((contextWindowTokens - reservedOutputTokens).coerceAtLeast(384) * 3.2f).toInt()
        val selected = mutableListOf<ChatMessage>()
        var usedChars = latestUserPrompt.length + systemPrompt.length

        for (m in history.asReversed()) {
            val txt = m.content.trim()
            if (txt.isEmpty()) continue
            if (usedChars + txt.length > charBudget && selected.isNotEmpty()) break
            usedChars += txt.length
            selected.add(0, ChatMessage(m.role, txt))
        }

        return buildList {
            if (systemPrompt.isNotBlank()) {
                add(ChatMessage("system", systemPrompt))
            }
            addAll(selected)
            add(ChatMessage("user", latestUserPrompt))
        }
    }

    private fun deriveTitle(text: String, attachments: List<ChatPersistedAttachment>): String {
        val candidate = text.replace('\n', ' ').trim()
        if (candidate.isNotBlank()) {
            return candidate.take(42).let { if (candidate.length > 42) "$it…" else it }
        }
        val firstAtt = attachments.firstOrNull()?.displayName
        return firstAtt?.take(42) ?: "New Chat"
    }

    private fun encodeAttachments(list: List<ChatPersistedAttachment>): String? =
        if (list.isEmpty()) null else json.encodeToString(list)

    private fun decodeAttachments(raw: String?): List<ChatPersistedAttachment> =
        if (raw.isNullOrBlank()) emptyList()
        else runCatching { json.decodeFromString<List<ChatPersistedAttachment>>(raw) }.getOrDefault(emptyList())

    private fun toUiMessage(e: ChatMessageEntity): ChatUiMessage = ChatUiMessage(
        id = e.id,
        sessionId = e.sessionId,
        role = e.role,
        content = e.content,
        attachments = decodeAttachments(e.attachmentsJson),
        createdAt = e.createdAt,
        elapsedMs = e.elapsedMs,
        tokensPerSec = e.tokensPerSec,
        modelName = e.modelName,
        isEdited = e.isEdited,
        orderIndex = e.orderIndex,
    )

    private fun stopActiveVoiceCaptureInternal(restoreDraft: Boolean) {
        liveVoiceWarmupJob?.cancel()
        liveVoiceWarmupJob = null
        recorderTranscribeJob?.cancel()
        recorderTranscribeJob = null
        activeLiveVoiceLlmReqId?.let(inferenceEngine::cancel)
        activeLiveVoiceLlmReqId = null
        liveChunkProcessor?.cancelAndPurge()
        liveChunkProcessor = null
        audioRecorder.cancel()
        liveAudioChunker?.reset()
        liveAudioChunker = null
        if (audioPlayer.playbackState.value.activeId == RECORDER_PREVIEW_ID) {
            audioPlayer.stop()
        }
        synchronized(liveVoiceCommitLock) { liveVoiceCommitted.setLength(0) }
        lastCapture = null
        if (restoreDraft) {
            local.update {
                it.copy(
                    composerText = liveVoiceBaseComposerText,
                    recorder = ChatRecorderUiState(visible = false),
                )
            }
        } else {
            local.update { it.copy(recorder = ChatRecorderUiState(visible = false)) }
        }
    }

    override fun onCleared() {
        stopActiveVoiceCaptureInternal(restoreDraft = false)
        audioPlayer.stop()
        super.onCleared()
    }

    private companion object {
        const val RECORDER_PREVIEW_ID = "__chat_recorder_preview__"
    }
}

internal fun markdownToSpeakableText(raw: String): String {
    if (raw.isBlank()) return ""
    val normalized = raw
        .replace(
            Regex("""```(?:chart|graph|bar|line|area|pie|donut|doughnut|plot|function|mermaid|diagram)[\s\S]*?```""", RegexOption.IGNORE_CASE),
            "\nChart or diagram omitted.\n",
        )
        .replace(Regex("""```(?:latex|math)([\s\S]*?)```""", RegexOption.IGNORE_CASE), " $1 ")
        .replace(Regex("""```[\s\S]*?```"""), "\nCode snippet omitted.\n")
        .replace("```", " ")
        .replace(Regex("""`([^`]+)`"""), "$1")
        .replace(Regex("""\[([^\]]+)]\([^)]+\)"""), "$1")
        .replace(Regex("""\\frac\{([^}]*)\}\{([^}]*)\}"""), "$1 over $2")
        .replace(Regex("""\\sqrt\{([^}]*)\}"""), "square root of $1")
        .replace(Regex("""\\text\{([^}]*)\}"""), "$1")
        .replace("\\times", " times ")
        .replace("\\propto", " proportional to ")
        .replace("\\[", " ")
        .replace("\\]", " ")
        .replace("\\(", " ")
        .replace("\\)", " ")
        .replace("$$", " ")
        .replace("$", "")
        .replace(Regex("""^>\s*\[!(NOTE|TIP|IMPORTANT|WARNING|CAUTION)]\s*""", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE)), "$1: ")
        .replace(Regex("""==(.*?)=="""), "$1")
        .replace(Regex("""^[ \t]*[#>\-*•]+\s*""", RegexOption.MULTILINE), "")
        .replace(Regex("""\*\*|__|\*|~~"""), "")

    return normalized
        .lines()
        .mapNotNull { line ->
            val clean = line.replace(Regex("""[ \t]+"""), " ").trim()
            if (clean.isEmpty()) null else clean
        }
        .joinToString("\n")
}

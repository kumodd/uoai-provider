package com.uoai.provider.chat

import androidx.compose.runtime.Immutable
import com.uoai.inference.ModelCapabilities
import com.uoai.inference.MultimodalImageInput
import com.uoai.tts.TtsModelPreset
import com.uoai.tts.audio.TtsPlaybackState
import com.uoai.tts.hardware.CompatibilityStatus
import kotlinx.serialization.Serializable

@Serializable
enum class ChatAttachmentKind(val label: String) {
    DOCUMENT("Document"),
    IMAGE("Image"),
    AUDIO("Audio"),
    VIDEO("Video"),
}

@Serializable
data class ChatPersistedAttachment(
    val id: String,
    val kind: ChatAttachmentKind,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val localPath: String = "",
    val thumbnailPath: String? = null,
    val summaryLine: String = "",
    val durationMs: Long? = null,
    val widthPx: Int? = null,
    val heightPx: Int? = null,
    val frameTimestampsSec: List<Double> = emptyList(),
    val extractedCharCount: Int = 0,
    val transcriptPreview: String? = null,
)

@Immutable
data class ChatPendingAttachment(
    val persisted: ChatPersistedAttachment,
    val isProcessing: Boolean = false,
    val progress: Float = 1f,
    val error: String? = null,
    val extractedDocumentText: String? = null,
    val imageInputs: List<MultimodalImageInput> = emptyList(),
    val audioWavBytes: ByteArray? = null,
    val audioPcm16k: FloatArray? = null,
    val audioTranscript: String? = null,
) {
    val id: String get() = persisted.id
    val kind: ChatAttachmentKind get() = persisted.kind
}

@Immutable
data class ChatUiMessage(
    val id: String,
    val sessionId: String,
    val role: String,
    val content: String,
    val attachments: List<ChatPersistedAttachment> = emptyList(),
    val createdAt: Long,
    val elapsedMs: Long? = null,
    val tokensPerSec: Float? = null,
    val modelName: String? = null,
    val isEdited: Boolean = false,
    val isStreaming: Boolean = false,
    val error: String? = null,
    val orderIndex: Long = 0L,
)

@Immutable
data class ChatUiSession(
    val id: String,
    val title: String,
    val systemPrompt: String = "",
    val modelId: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
)

enum class AudioRecordPhase {
    IDLE,
    RECORDING,
    PAUSED,
    STOPPED_READY,
    TRANSCRIBING,
}

@Immutable
data class ChatRecorderUiState(
    val visible: Boolean = false,
    val phase: AudioRecordPhase = AudioRecordPhase.IDLE,
    val elapsedMs: Long = 0L,
    val amplitude: Float = 0f,
    val hasRecording: Boolean = false,
    val transcribedText: String = "",
    val transcribeError: String? = null,
    val asrSourceLabel: String = "",
    val isPlayingPreview: Boolean = false,
)

@Immutable
data class ChatTtsCandidate(
    val preset: TtsModelPreset,
    val isInstalled: Boolean,
    val compatibility: CompatibilityStatus,
    val estimatedRamMb: Long,
    val reason: String,
)

@Immutable
data class ChatTtsPromptState(
    val messageId: String,
    val messageText: String,
    val candidates: List<ChatTtsCandidate> = emptyList(),
    val availableRamMb: Long = 0L,
    val busyPresetId: String? = null,
    val downloadProgress: Float? = null,
    val statusText: String? = null,
    val error: String? = null,
)

@Immutable
data class ChatUiState(
    val sessions: List<ChatUiSession> = emptyList(),
    val activeSession: ChatUiSession? = null,
    val messages: List<ChatUiMessage> = emptyList(),
    val composerText: String = "",
    val pendingAttachments: List<ChatPendingAttachment> = emptyList(),
    val isGenerating: Boolean = false,
    val activeCapabilities: ModelCapabilities = ModelCapabilities(),
    val maxTokensOverride: Int? = null,
    val temperatureOverride: Float? = null,
    val recorder: ChatRecorderUiState = ChatRecorderUiState(),
    val ttsPlayback: TtsPlaybackState = TtsPlaybackState(),
    val synthesizingTtsMessageId: String? = null,
    val ttsError: String? = null,
    val ttsPrompt: ChatTtsPromptState? = null,
    val searchQuery: String = "",
    val chatError: String? = null,
    val infoMessage: String? = null,
)

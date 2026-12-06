package com.uoai.provider.presentation

import android.app.Activity
import android.graphics.BitmapFactory
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.mimeTypes
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.uoai.inference.ModelCapabilities
import com.uoai.inference.ModelState
import com.uoai.provider.chat.*
import com.uoai.provider.ui.components.MarkdownText
import com.uoai.provider.ui.components.StatusPill
import com.uoai.provider.ui.components.ThinkingDotsIndicator
import com.uoai.provider.ui.components.formatFileSize
import com.uoai.provider.ui.components.formatTokenShort
import com.uoai.provider.ui.theme.ProviderThemeDefaults
import com.uoai.tts.audio.TtsPlaybackState
import com.uoai.tts.hardware.CompatibilityStatus
import kotlinx.coroutines.launch
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun ChatsTab(
    chatState: ChatUiState,
    dashboardState: DashboardUiState,
    onSelectLocalModel: (String) -> Unit,
    onLoadModel: () -> Unit,
    onUnloadModel: () -> Unit,
    onOpenModelsTab: () -> Unit,
    onOpenTtsTab: () -> Unit,
    onNewChat: () -> Unit,
    onSelectChat: (String) -> Unit,
    onRenameChat: (String, String) -> Unit,
    onDeleteChat: (String) -> Unit,
    onClearChat: () -> Unit,
    onUpdateSearchQuery: (String) -> Unit,
    onUpdateComposerText: (String) -> Unit,
    onSendMessage: () -> Unit,
    onStopGeneration: () -> Unit,
    onRegenerateResponse: (String) -> Unit,
    onEditAndResubmit: (String, String) -> Unit,
    onUpdateSystemPrompt: (String) -> Unit,
    onUpdateGenerationOverrides: (Int?, Float?) -> Unit,
    onPickFiles: () -> Unit,
    onPickImages: () -> Unit,
    onCapturePhoto: () -> Unit,
    onPickAudio: () -> Unit,
    onPickVideo: () -> Unit,
    onDropUris: (List<android.net.Uri>) -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onTranscribeAudioAttachment: (String) -> Unit,
    onStartRecording: () -> Unit,
    onPauseRecording: () -> Unit,
    onResumeRecording: () -> Unit,
    onStopRecording: () -> Unit,
    onCancelRecording: () -> Unit,
    onToggleMessageTts: (ChatUiMessage) -> Unit,
    onStopTtsPlayback: () -> Unit,
    onConfirmLoadTtsCandidate: (String) -> Unit,
    onDismissTtsPrompt: () -> Unit,
    onDismissError: () -> Unit,
    showHistoryButton: Boolean = true,
    onOpenDrawer: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val sc = ProviderThemeDefaults.statusColors
    val context = LocalContext.current
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    var showAttachmentMenu by remember { mutableStateOf(false) }
    var showModelPicker by remember { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var showTuningDialog by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<ChatUiSession?>(null) }
    var deleteTarget by remember { mutableStateOf<ChatUiSession?>(null) }
    var editMessageTarget by remember { mutableStateOf<ChatUiMessage?>(null) }
    var unsupportedFeatureNote by remember { mutableStateOf<String?>(null) }
    var isDraggingOver by remember { mutableStateOf(false) }

    val modelStatus = dashboardState.model
    val llmState = modelStatus.state
    val llmReady = llmState == ModelState.READY || llmState == ModelState.GENERATING
    val llmBusy = llmState in setOf(ModelState.LOADING, ModelState.DOWNLOADING, ModelState.VERIFYING, ModelState.UNLOADING)
    val caps = chatState.activeCapabilities

    val dndTarget = remember {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) {
                isDraggingOver = true
            }

            override fun onExited(event: DragAndDropEvent) {
                isDraggingOver = false
            }

            override fun onEnded(event: DragAndDropEvent) {
                isDraggingOver = false
            }

            override fun onDrop(event: DragAndDropEvent): Boolean {
                isDraggingOver = false
                val dragEvent = event.toAndroidDragEvent()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    (context as? Activity)?.requestDragAndDropPermissions(dragEvent)
                }
                val clip = dragEvent.clipData ?: return false
                val uris = buildList {
                    for (i in 0 until clip.itemCount) {
                        clip.getItemAt(i).uri?.let(::add)
                    }
                }
                if (uris.isNotEmpty()) {
                    onDropUris(uris)
                    return true
                }
                return false
            }
        }
    }

    // Dialogs
    renameTarget?.let { target ->
        RenameChatDialog(
            initialTitle = target.title,
            onDismiss = { renameTarget = null },
            onConfirm = { newTitle ->
                onRenameChat(target.id, newTitle)
                renameTarget = null
            },
        )
    }

    deleteTarget?.let { target ->
        DeleteChatDialog(
            sessionTitle = target.title,
            onDismiss = { deleteTarget = null },
            onConfirm = {
                onDeleteChat(target.id)
                deleteTarget = null
            },
        )
    }

    editMessageTarget?.let { target ->
        EditPromptDialog(
            initialText = target.content,
            onDismiss = { editMessageTarget = null },
            onConfirm = { edited ->
                onEditAndResubmit(target.id, edited)
                editMessageTarget = null
            },
        )
    }

    if (showTuningDialog) {
        SessionTuningDialog(
            systemPrompt = chatState.activeSession?.systemPrompt.orEmpty(),
            maxTokensOverride = chatState.maxTokensOverride,
            defaultMaxTokens = dashboardState.settings.maxOutputTokens,
            temperatureOverride = chatState.temperatureOverride,
            defaultTemperature = dashboardState.settings.temperature,
            onDismiss = { showTuningDialog = false },
            onApply = { sys, maxTok, temp ->
                onUpdateSystemPrompt(sys)
                onUpdateGenerationOverrides(maxTok, temp)
                showTuningDialog = false
            },
        )
    }

    chatState.ttsPrompt?.let { prompt ->
        TtsLoadConfirmationDialog(
            prompt = prompt,
            onSelectAndLoad = onConfirmLoadTtsCandidate,
            onOpenTtsSettings = {
                onDismissTtsPrompt()
                onOpenTtsTab()
            },
            onDismiss = onDismissTtsPrompt,
        )
    }

    if (showAttachmentMenu) {
        AttachmentPickerDialog(
            capabilities = caps,
            onDismiss = { showAttachmentMenu = false },
            onCapturePhoto = {
                showAttachmentMenu = false
                if (caps.vision) {
                    onCapturePhoto()
                } else {
                    unsupportedFeatureNote = caps.visionUnsupportedReason
                        ?: "Camera image input requires a vision-enabled model."
                }
            },
            onPickImages = {
                showAttachmentMenu = false
                if (caps.vision) {
                    onPickImages()
                } else {
                    unsupportedFeatureNote = caps.visionUnsupportedReason
                        ?: "Images are disabled because the selected LLM has no vision encoder."
                }
            },
            onPickFiles = {
                showAttachmentMenu = false
                onPickFiles()
            },
            onPickAudio = {
                showAttachmentMenu = false
                onPickAudio()
            },
            onPickVideo = {
                showAttachmentMenu = false
                if (caps.video) {
                    onPickVideo()
                } else {
                    unsupportedFeatureNote = caps.videoUnsupportedReason
                        ?: "Video analysis requires a Gemma 4 model with verified native video and vision capabilities."
                }
            },
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
            .dragAndDropTarget(
                shouldStartDragAndDrop = { evt ->
                    evt.mimeTypes().isNotEmpty() || true
                },
                target = dndTarget,
            ),
    ) {
        // 1. Compact Top Conversation & Model Bar
        Surface(
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (showHistoryButton) {
                        IconButton(
                            onClick = onOpenDrawer,
                            modifier = Modifier.size(40.dp),
                        ) {
                            Icon(Icons.Rounded.Menu, contentDescription = "Open drawer")
                        }
                    }

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(enabled = chatState.messages.isNotEmpty()) {
                                    chatState.activeSession?.let { renameTarget = it }
                                }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = chatState.activeSession?.title ?: "New Chat",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(
                                            when {
                                                llmReady -> sc.ready
                                                llmBusy -> sc.warning
                                                dashboardState.modelInstalled -> MaterialTheme.colorScheme.primary
                                                else -> sc.neutral
                                            },
                                        ),
                                )
                                Text(
                                    text = when {
                                        llmState == ModelState.DOWNLOADING ->
                                            "Downloading ${modelStatus.downloadingFileName ?: "model"}…"
                                        modelStatus.model != null -> modelStatus.model?.name ?: "Model"
                                        else -> "No LLM installed"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        // Model quick switcher + load trigger
                        Box {
                            FilledTonalButton(
                                onClick = { showModelPicker = true },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.height(32.dp),
                            ) {
                                val dlPct = modelStatus.loadProgress?.let { (it * 100).toInt() }
                                Text(
                                    text = when {
                                        llmReady -> "Model ✓"
                                        llmState == ModelState.DOWNLOADING -> if (dlPct != null) "DL $dlPct%" else "Downloading"
                                        llmState == ModelState.VERIFYING -> "Verifying…"
                                        llmBusy -> "Loading…"
                                        dashboardState.modelInstalled -> "Load LLM"
                                        else -> "Models"
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                )
                                Icon(Icons.Rounded.ArrowDropDown, null, Modifier.size(16.dp))
                            }
                            DropdownMenu(
                                expanded = showModelPicker,
                                onDismissRequest = { showModelPicker = false },
                            ) {
                                if (dashboardState.modelInstalled) {
                                    if (!llmReady && !llmBusy) {
                                        DropdownMenuItem(
                                            text = { Text("Load selected model") },
                                            leadingIcon = { Icon(Icons.Rounded.PlayArrow, null) },
                                            onClick = {
                                                showModelPicker = false
                                                onLoadModel()
                                            },
                                        )
                                    } else if (llmReady) {
                                        DropdownMenuItem(
                                            text = { Text("Unload active model") },
                                            leadingIcon = { Icon(Icons.Rounded.Eject, null) },
                                            onClick = {
                                                showModelPicker = false
                                                onUnloadModel()
                                            },
                                        )
                                    }
                                    HorizontalDivider()
                                }
                                dashboardState.localModels.forEach { localModel ->
                                    val selected = modelStatus.model?.name == localModel.name
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                localModel.name + if (selected) " ✓" else "",
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        },
                                        leadingIcon = {
                                            Icon(
                                                if (localModel.id.startsWith("gemma-4")) Icons.Rounded.AutoAwesome else Icons.Rounded.SmartToy,
                                                null,
                                            )
                                        },
                                        onClick = {
                                            showModelPicker = false
                                            if (!selected) {
                                                onSelectLocalModel("${localModel.name}.${localModel.format ?: "litertlm"}")
                                            } else if (!llmReady && !llmBusy) {
                                                onLoadModel()
                                            }
                                        },
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text("Manage Models & Downloads") },
                                    leadingIcon = { Icon(Icons.Rounded.Tune, null) },
                                    onClick = {
                                        showModelPicker = false
                                        onOpenModelsTab()
                                    },
                                )
                            }
                        }

                        IconButton(onClick = onNewChat, modifier = Modifier.size(40.dp)) {
                            Icon(Icons.Rounded.EditNote, contentDescription = "New Chat")
                        }

                        Box {
                            IconButton(onClick = { showOverflowMenu = true }, modifier = Modifier.size(40.dp)) {
                                Icon(Icons.Rounded.MoreVert, contentDescription = "Chat actions")
                            }
                            DropdownMenu(
                                expanded = showOverflowMenu,
                                onDismissRequest = { showOverflowMenu = false },
                            ) {
                                DropdownMenuItem(
                                    text = { Text("New Chat") },
                                    leadingIcon = { Icon(Icons.Rounded.Add, null) },
                                    onClick = { showOverflowMenu = false; onNewChat() },
                                )
                                DropdownMenuItem(
                                    text = { Text("System Prompt & Params") },
                                    leadingIcon = { Icon(Icons.Rounded.Tune, null) },
                                    onClick = { showOverflowMenu = false; showTuningDialog = true },
                                )
                                if (chatState.messages.isNotEmpty() && chatState.activeSession != null) {
                                    DropdownMenuItem(
                                        text = { Text("Rename Chat") },
                                        leadingIcon = { Icon(Icons.Rounded.Edit, null) },
                                        onClick = {
                                            showOverflowMenu = false
                                            renameTarget = chatState.activeSession
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Clear Conversation") },
                                        leadingIcon = { Icon(Icons.Rounded.DeleteSweep, null) },
                                        onClick = { showOverflowMenu = false; onClearChat() },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Delete Chat") },
                                        leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null, tint = MaterialTheme.colorScheme.error) },
                                        onClick = {
                                            showOverflowMenu = false
                                            deleteTarget = chatState.activeSession
                                        },
                                    )
                                }
                            }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }

            // 2. Informative Model / Error / Unsupported Capability Banners
            val activeBanner = chatState.chatError ?: chatState.ttsError ?: unsupportedFeatureNote
            if (activeBanner != null) {
                Surface(
                    color = sc.errorContainer.copy(alpha = 0.85f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(Icons.Rounded.Info, null, tint = sc.error, modifier = Modifier.size(18.dp))
                        Text(
                            text = activeBanner,
                            style = MaterialTheme.typography.bodySmall,
                            color = sc.error,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = {
                                unsupportedFeatureNote = null
                                onDismissError()
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        ) { Text("Dismiss") }
                    }
                }
            }

            // 3. Message Timeline or ChatGPT-Style Empty Welcome Canvas
            val listState = rememberLazyListState()
            val msgs = chatState.messages
            var autoFollowBottom by remember(chatState.activeSession?.id) { mutableStateOf(true) }
            val isNearBottom by remember {
                derivedStateOf {
                    val info = listState.layoutInfo
                    val total = info.totalItemsCount
                    if (total == 0) return@derivedStateOf true
                    val lastVisible = info.visibleItemsInfo.lastOrNull() ?: return@derivedStateOf true
                    lastVisible.index >= total - 1
                }
            }

            val latestIsNearBottom by rememberUpdatedState(isNearBottom)
            val scrollFollowInterruptConnection = remember {
                object : NestedScrollConnection {
                    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                        if (source == NestedScrollSource.UserInput) {
                            if (available.y > 0f) {
                                // User dragged down to scroll UP away from bottom: yield auto-follow immediately.
                                autoFollowBottom = false
                            } else if (available.y < 0f && latestIsNearBottom) {
                                autoFollowBottom = true
                            }
                        }
                        return Offset.Zero
                    }
                }
            }

            LaunchedEffect(listState.isScrollInProgress) {
                if (!listState.isScrollInProgress && latestIsNearBottom) {
                    autoFollowBottom = true
                }
            }

            // Always follow newly submitted user/assistant turns cleanly from the bottom.
            var lastTrackedMsgId by remember(chatState.activeSession?.id) { mutableStateOf<String?>(null) }
            LaunchedEffect(msgs.size, msgs.lastOrNull()?.id) {
                val tailId = msgs.lastOrNull()?.id
                if (tailId != null && tailId != lastTrackedMsgId) {
                    lastTrackedMsgId = tailId
                    autoFollowBottom = true
                    val anchorIdx = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                    listState.scrollToItem(anchorIdx)
                }
            }

            // Pin to bottom sentinel while auto-following streaming growth without snapping tall items to offset 0.
            LaunchedEffect(msgs.size, msgs.lastOrNull()?.content?.length, msgs.lastOrNull()?.isStreaming, autoFollowBottom) {
                if (msgs.isNotEmpty() && autoFollowBottom && !listState.isScrollInProgress) {
                    val anchorIdx = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                    listState.scrollToItem(anchorIdx)
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                if (msgs.isEmpty()) {
                    ChatWelcomeCanvas(
                        modelName = modelStatus.model?.name,
                        modelInstalled = dashboardState.modelInstalled,
                        llmReady = llmReady,
                        llmBusy = llmBusy,
                        capabilities = caps,
                        onLoadModel = onLoadModel,
                        onOpenModelsTab = onOpenModelsTab,
                        onPickStarter = { text -> onUpdateComposerText(text) },
                        onExplainUnsupported = { msg -> unsupportedFeatureNote = msg },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        modifier = Modifier
                            .fillMaxSize()
                            .nestedScroll(scrollFollowInterruptConnection),
                    ) {
                        items(msgs, key = { it.id }) { msg ->
                            ChatMessageBubble(
                                message = msg,
                                playbackState = chatState.ttsPlayback,
                                isSynthesizingTts = chatState.synthesizingTtsMessageId == msg.id,
                                canRegenerate = !chatState.isGenerating,
                                canEdit = !chatState.isGenerating,
                                onCopy = { clipboard.setText(AnnotatedString(msg.content)) },
                                onToggleTts = { onToggleMessageTts(msg) },
                                onStopTts = onStopTtsPlayback,
                                onRegenerate = { onRegenerateResponse(msg.id) },
                                onEdit = { editMessageTarget = msg },
                            )
                        }
                        item(key = "chat_bottom_anchor") {
                            Spacer(Modifier.height(2.dp))
                        }
                    }

                    androidx.compose.animation.AnimatedVisibility(
                        visible = !isNearBottom,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 12.dp),
                    ) {
                        SmallFloatingActionButton(
                            onClick = {
                                scope.launch {
                                    autoFollowBottom = true
                                    val anchorIdx = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                                    if (msgs.isNotEmpty()) listState.animateScrollToItem(anchorIdx)
                                }
                            },
                            containerColor = MaterialTheme.colorScheme.surface,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        ) {
                            Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "Scroll to latest")
                        }
                    }
                }

                if (isDraggingOver) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.88f),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Icon(
                                Icons.Rounded.UploadFile,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(48.dp),
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "Drop files, images, audio, or video to attach",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                    }
                }
            }

            // 4. Compact ChatGPT-Style Bottom Composer (Attachments dialog + one-tap inline Auto-ASR Mic)
            ChatBottomComposer(
                composerText = chatState.composerText,
                modelLabel = modelStatus.model?.name,
                llmReady = llmReady,
                isGenerating = chatState.isGenerating,
                pendingAttachments = chatState.pendingAttachments,
                recorder = chatState.recorder,
                onOpenAttachmentDialog = { showAttachmentMenu = true },
                onUpdateText = onUpdateComposerText,
                onSend = onSendMessage,
                onStop = onStopGeneration,
                onStartRecording = onStartRecording,
                onPauseRecording = onPauseRecording,
                onResumeRecording = onResumeRecording,
                onStopRecording = onStopRecording,
                onCancelRecording = onCancelRecording,
                onRemoveAttachment = onRemoveAttachment,
                onTranscribeAudioAttachment = onTranscribeAudioAttachment,
            )
    }
}

@Composable
internal fun UnifiedAppDrawerContent(
    sessions: List<ChatUiSession>,
    activeSessionId: String?,
    searchQuery: String,
    currentSection: String,
    apiServerRunning: Boolean,
    modelReady: Boolean,
    modelInstalled: Boolean,
    modelName: String?,
    pendingClients: Int,
    onUpdateSearch: (String) -> Unit,
    onNewChat: () -> Unit,
    onSelectChat: (String) -> Unit,
    onRenameChat: (ChatUiSession) -> Unit,
    onDeleteChat: (ChatUiSession) -> Unit,
    onClearCurrentChat: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenOverview: () -> Unit,
    onOpenClients: () -> Unit,
    onOpenPlugins: () -> Unit,
) {
    val sc = ProviderThemeDefaults.statusColors
    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("UOAI", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            IconButton(onClick = onClearCurrentChat, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Rounded.DeleteSweep, contentDescription = "Clear current chat", modifier = Modifier.size(19.dp))
            }
        }

        Button(
            onClick = onNewChat,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().height(42.dp),
        ) {
            Icon(Icons.Rounded.EditNote, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("New Chat")
        }

        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth().height(40.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Rounded.Search, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(17.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (searchQuery.isEmpty()) {
                        Text(
                            "Search chats…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    BasicTextField(
                        value = searchQuery,
                        onValueChange = onUpdateSearch,
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { onUpdateSearch("") }, modifier = Modifier.size(24.dp)) {
                        Icon(Icons.Rounded.Close, "Clear search", Modifier.size(15.dp))
                    }
                }
            }
        }

        if (sessions.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (searchQuery.isBlank()) "Your saved chats appear here." else "No matching chats.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(sessions, key = { it.id }) { session ->
                    val isSelected = currentSection == "chats" && session.id == activeSessionId
                    Surface(
                        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f) else Color.Transparent,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectChat(session.id) },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = session.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = formatRelativeTimestamp(session.updatedAt),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(
                                onClick = { onRenameChat(session) },
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(Icons.Rounded.Edit, "Rename", Modifier.size(15.dp))
                            }
                            IconButton(
                                onClick = { onDeleteChat(session) },
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(Icons.Rounded.DeleteOutline, "Delete", Modifier.size(15.dp), tint = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        // All App Sections neatly reachable inside the Drawer
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            DrawerSectionNavRow(
                icon = Icons.Rounded.Tune,
                label = "Models",
                selected = currentSection == "models",
                badgeText = when {
                    modelReady -> modelName ?: "Ready"
                    modelInstalled -> "Installed"
                    else -> "Setup"
                },
                badgeColor = if (modelReady) sc.ready else if (modelInstalled) MaterialTheme.colorScheme.primary else sc.neutral,
                onClick = onOpenModels,
            )
            DrawerSectionNavRow(
                icon = Icons.Rounded.Dashboard,
                label = "Overview",
                selected = currentSection == "overview",
                badgeText = if (apiServerRunning) "Live" else "Stopped",
                badgeColor = if (apiServerRunning) sc.ready else sc.neutral,
                onClick = onOpenOverview,
            )
            DrawerSectionNavRow(
                icon = Icons.Rounded.Apps,
                label = "Clients",
                selected = currentSection == "clients",
                badgeText = if (pendingClients > 0) "$pendingClients pending" else null,
                badgeColor = sc.warning,
                onClick = onOpenClients,
            )
            DrawerSectionNavRow(
                icon = Icons.Rounded.Extension,
                label = "Plugins",
                selected = currentSection == "plugins",
                badgeText = null,
                badgeColor = sc.neutral,
                onClick = onOpenPlugins,
            )
        }
    }
}

@Composable
private fun DrawerSectionNavRow(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    badgeText: String?,
    badgeColor: Color,
    onClick: () -> Unit,
) {
    Surface(
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(19.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            if (!badgeText.isNullOrBlank()) {
                Surface(
                    color = badgeColor.copy(alpha = 0.14f),
                    shape = RoundedCornerShape(999.dp),
                ) {
                    Text(
                        text = badgeText,
                        style = MaterialTheme.typography.labelSmall,
                        color = badgeColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .widthIn(max = 105.dp)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatWelcomeCanvas(
    modelName: String?,
    modelInstalled: Boolean,
    llmReady: Boolean,
    llmBusy: Boolean,
    capabilities: ModelCapabilities,
    onLoadModel: () -> Unit,
    onOpenModelsTab: () -> Unit,
    onPickStarter: (String) -> Unit,
    onExplainUnsupported: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Spacer(Modifier.height(4.dp))
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            shape = CircleShape,
            modifier = Modifier.size(48.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    Icons.Rounded.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
        Text(
            text = if (modelName != null) "Chatting privately with $modelName" else "Offline Multimodal Chats",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CapabilityBadge("Text", enabled = true)
            CapabilityBadge("Docs", enabled = capabilities.documentContext)
            CapabilityBadge(
                label = "Images",
                enabled = capabilities.vision,
                onClick = if (!capabilities.vision) {
                    {
                        onExplainUnsupported(
                            capabilities.visionUnsupportedReason
                                ?: "Select a vision-enabled LLM (such as Gemma 4 E2B/E4B) to unlock image understanding.",
                        )
                    }
                } else null,
            )
            CapabilityBadge(
                label = "Audio",
                enabled = capabilities.audio,
                onClick = if (!capabilities.audio) {
                    {
                        onExplainUnsupported(
                            capabilities.audioUnsupportedReason
                                ?: "Select Gemma 4 E2B/E4B for direct audio input, or record audio to transcribe offline with ASR.",
                        )
                    }
                } else null,
            )
            CapabilityBadge(
                label = "Gemma 4 Video",
                enabled = capabilities.video,
                onClick = if (!capabilities.video) {
                    {
                        onExplainUnsupported(
                            capabilities.videoUnsupportedReason
                                ?: "Video understanding requires a Gemma 4 build with verified native video and vision capabilities.",
                        )
                    }
                } else null,
            )
        }

        if (!llmReady) {
            if (modelInstalled) {
                Button(onClick = onLoadModel, enabled = !llmBusy) {
                    Icon(Icons.Rounded.PlayArrow, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (llmBusy) "Loading Model…" else "Load ${modelName ?: "Model"} to Start")
                }
            } else {
                OutlinedButton(onClick = onOpenModelsTab) {
                    Icon(Icons.Rounded.CloudDownload, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Download Gemma 4 or Qwen in Models")
                }
            }
        }

        val starters = buildList {
            add("Summarize complex code cleanly" to "Write a clean Kotlin coroutine retry helper with exponential backoff and explain each step.")
            add("Analyze an attached file" to "Summarize the main takeaways and any risks from the attached document.")
            if (capabilities.vision) {
                add("Inspect an attached image" to "Describe everything visible in this image carefully, including any text.")
            } else {
                add("Brainstorm & structure ideas" to "Give me a structured pros and cons table for on-device AI vs cloud APIs on Android.")
            }
        }

        Column(
            modifier = Modifier.fillMaxWidth().widthIn(max = 560.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            starters.forEach { (title, prompt) ->
                OutlinedCard(
                    onClick = { onPickStarter(prompt) },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(title, style = MaterialTheme.typography.labelLarge)
                        Text(
                            prompt,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CapabilityBadge(label: String, enabled: Boolean, onClick: (() -> Unit)? = null) {
    val sc = ProviderThemeDefaults.statusColors
    val pillModifier = if (onClick != null) Modifier.clip(RoundedCornerShape(999.dp)).clickable(onClick = onClick) else Modifier
    Surface(
        color = if (enabled) sc.readyContainer else MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(999.dp),
        modifier = pillModifier,
    ) {
        Text(
            text = if (enabled) "$label ✓" else "$label N/A",
            style = MaterialTheme.typography.labelSmall,
            color = if (enabled) sc.ready else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun ChatMessageBubble(
    message: ChatUiMessage,
    playbackState: TtsPlaybackState,
    isSynthesizingTts: Boolean,
    canRegenerate: Boolean,
    canEdit: Boolean,
    onCopy: () -> Unit,
    onToggleTts: () -> Unit,
    onStopTts: () -> Unit,
    onRegenerate: () -> Unit,
    onEdit: () -> Unit,
) {
    val isUser = message.role == "user"
    val isThisPlaying = playbackState.activeId == message.id && playbackState.isPlaying
    val isThisPaused = playbackState.activeId == message.id && playbackState.isPaused
    val isThisAudioActive = isThisPlaying || isThisPaused
    var copied by remember(message.content) { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            kotlinx.coroutines.delay(1400L)
            copied = false
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        if (isUser) {
            Spacer(Modifier.width(44.dp))
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(topStart = 18.dp, topEnd = 4.dp, bottomStart = 18.dp, bottomEnd = 18.dp),
                modifier = Modifier.widthIn(max = 560.dp),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 13.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (message.attachments.isNotEmpty()) {
                        message.attachments.forEach { att ->
                            PersistedAttachmentPreviewCard(att)
                        }
                    }
                    if (message.content.isNotBlank()) {
                        Text(
                            text = message.content,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = buildString {
                                append(formatTime(message.createdAt))
                                if (message.isEdited) append(" · Edited")
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.72f),
                        )
                        Spacer(Modifier.weight(1f))
                        if (canEdit) {
                            IconButton(onClick = onEdit, modifier = Modifier.size(22.dp)) {
                                Icon(Icons.Rounded.Edit, "Edit & resubmit", Modifier.size(14.dp))
                            }
                        }
                        IconButton(
                            onClick = { onCopy(); copied = true },
                            modifier = Modifier.size(22.dp),
                        ) {
                            Icon(
                                if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                "Copy message",
                                Modifier.size(14.dp),
                            )
                        }
                    }
                }
            }
        } else {
            // Open full-width ChatGPT-style assistant response without boxed borders or streaming progress clutter
            Column(
                modifier = Modifier.fillMaxWidth().widthIn(max = 760.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = CircleShape,
                        modifier = Modifier.size(20.dp),
                    ) {
                        val pulseScale = if (message.isStreaming) {
                            val transition = rememberInfiniteTransition(label = "assistantPulse")
                            val animated by transition.animateFloat(
                                initialValue = 0.88f,
                                targetValue = 1.16f,
                                animationSpec = infiniteRepeatable(
                                    animation = tween(durationMillis = 680),
                                    repeatMode = RepeatMode.Reverse,
                                ),
                                label = "pulseScale",
                            )
                            animated
                        } else {
                            1f
                        }
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Rounded.AutoAwesome,
                                null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .size(12.dp)
                                    .graphicsLayer {
                                        scaleX = pulseScale
                                        scaleY = pulseScale
                                    },
                            )
                        }
                    }
                    Text(
                        text = message.modelName ?: "Assistant",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = buildString {
                            if (message.isStreaming) {
                                append(if (message.content.isBlank()) "Thinking…" else "Streaming")
                            } else {
                                append(formatTime(message.createdAt))
                                message.tokensPerSec?.let { append(String.format(Locale.US, " · %.1f tok/s", it)) }
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (message.isStreaming) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (message.content.isNotBlank()) {
                    MarkdownText(
                        markdown = message.content,
                        modifier = Modifier.fillMaxWidth(),
                        isStreaming = message.isStreaming,
                    )
                } else if (message.isStreaming) {
                    ThinkingDotsIndicator(
                        label = "Thinking",
                        modifier = Modifier.padding(vertical = 2.dp),
                    )
                }

                    if (isSynthesizingTts || isThisAudioActive) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = when {
                                            isThisPlaying -> if (playbackState.durationMs > 0L) {
                                                "Speaking · ${formatMMSS(playbackState.positionMs)} / ${formatMMSS(playbackState.durationMs)}"
                                            } else {
                                                "Streaming speech · ${formatMMSS(playbackState.positionMs)}"
                                            }
                                            isThisPaused -> if (playbackState.durationMs > 0L) {
                                                "Paused · ${formatMMSS(playbackState.positionMs)} / ${formatMMSS(playbackState.durationMs)}"
                                            } else {
                                                "Paused · ${formatMMSS(playbackState.positionMs)}"
                                            }
                                            else -> "Preparing voice audio…"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    TextButton(
                                        onClick = onStopTts,
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier.height(24.dp),
                                    ) {
                                        Text("Stop", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                                if (isSynthesizingTts && !isThisAudioActive) {
                                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                } else {
                                    LinearProgressIndicator(
                                        progress = { playbackState.progress },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }
                    }

                    if (!message.isStreaming && message.content.isNotBlank()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(
                                onClick = onToggleTts,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier.height(30.dp),
                            ) {
                                if (isSynthesizingTts && !isThisAudioActive) {
                                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(
                                        imageVector = when {
                                            isThisPlaying -> Icons.Rounded.Pause
                                            isThisPaused -> Icons.Rounded.PlayArrow
                                            else -> Icons.AutoMirrored.Rounded.VolumeUp
                                        },
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    when {
                                        isSynthesizingTts -> "Loading…"
                                        isThisPlaying -> "Pause"
                                        isThisPaused -> "Resume"
                                        else -> "Listen"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }

                            TextButton(
                                onClick = { onCopy(); copied = true },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier.height(30.dp),
                            ) {
                                Icon(
                                    if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                    null,
                                    Modifier.size(15.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(if (copied) "Copied" else "Copy", style = MaterialTheme.typography.labelSmall)
                            }

                            if (canRegenerate) {
                                TextButton(
                                    onClick = onRegenerate,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    modifier = Modifier.height(30.dp),
                                ) {
                                    Icon(Icons.Rounded.Refresh, null, Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Regenerate", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
        }
    }
}

@Composable
private fun PersistedAttachmentPreviewCard(att: ChatPersistedAttachment) {
    Surface(
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ThumbnailOrIcon(att.thumbnailPath, att.kind)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(att.displayName, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    buildString {
                        append(att.kind.label)
                        if (att.sizeBytes > 0) append(" · ${formatFileSize(att.sizeBytes)}")
                        if (att.summaryLine.isNotBlank()) append(" · ${att.summaryLine}")
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ThumbnailOrIcon(thumbPath: String?, kind: ChatAttachmentKind) {
    val bmp = remember(thumbPath) {
        thumbPath?.takeIf { File(it).isFile }?.let { path ->
            runCatching { BitmapFactory.decodeFile(path)?.asImageBitmap() }.getOrNull()
        }
    }
    if (bmp != null) {
        Image(
            bitmap = bmp,
            contentDescription = kind.label,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(8.dp)),
        )
    } else {
        val icon = when (kind) {
            ChatAttachmentKind.DOCUMENT -> Icons.AutoMirrored.Rounded.InsertDriveFile
            ChatAttachmentKind.IMAGE -> Icons.Rounded.Image
            ChatAttachmentKind.AUDIO -> Icons.Rounded.AudioFile
            ChatAttachmentKind.VIDEO -> Icons.Rounded.VideoFile
        }
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.size(44.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
            }
        }
    }
}

@Composable
private fun ChatBottomComposer(
    composerText: String,
    modelLabel: String?,
    llmReady: Boolean,
    isGenerating: Boolean,
    pendingAttachments: List<ChatPendingAttachment>,
    recorder: ChatRecorderUiState,
    onOpenAttachmentDialog: () -> Unit,
    onUpdateText: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onStartRecording: () -> Unit,
    onPauseRecording: () -> Unit,
    onResumeRecording: () -> Unit,
    onStopRecording: () -> Unit,
    onCancelRecording: () -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onTranscribeAudioAttachment: (String) -> Unit,
) {
    val sc = ProviderThemeDefaults.statusColors
    val isRecordingOrPaused = recorder.phase == AudioRecordPhase.RECORDING || recorder.phase == AudioRecordPhase.PAUSED
    val isTranscribing = recorder.phase == AudioRecordPhase.TRANSCRIBING

    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // Pending attachment chips with progress bars & removal buttons
            AnimatedVisibility(visible = pendingAttachments.isNotEmpty()) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    items(pendingAttachments, key = { it.id }) { att ->
                        PendingAttachmentChip(
                            att = att,
                            onRemove = { onRemoveAttachment(att.id) },
                            onTranscribe = { onTranscribeAudioAttachment(att.id) },
                        )
                    }
                }
            }

            // Minimal inline voice-to-text bar: Start -> Stop (Check) -> Auto ASR directly into textfield
            AnimatedVisibility(visible = recorder.visible) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(
                        1.dp,
                        if (recorder.phase == AudioRecordPhase.RECORDING) sc.error.copy(alpha = 0.55f)
                        else MaterialTheme.colorScheme.primary.copy(alpha = 0.45f),
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (isTranscribing) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "Transcribing (${recorder.asrSourceLabel})…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = onCancelRecording,
                                modifier = Modifier.size(30.dp),
                            ) {
                                Icon(Icons.Rounded.Close, contentDescription = "Cancel transcription", modifier = Modifier.size(16.dp))
                            }
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Mic,
                                contentDescription = null,
                                tint = if (recorder.phase == AudioRecordPhase.RECORDING) sc.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = if (recorder.phase == AudioRecordPhase.PAUSED) {
                                    "Paused ${formatMMSS(recorder.elapsedMs)}"
                                } else {
                                    "Live ASR · ${formatMMSS(recorder.elapsedMs)}"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = if (recorder.phase == AudioRecordPhase.RECORDING) sc.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            LinearProgressIndicator(
                                progress = {
                                    if (recorder.phase == AudioRecordPhase.RECORDING) {
                                        recorder.amplitude.coerceIn(0.06f, 1f)
                                    } else {
                                        0.06f
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = {
                                    if (recorder.phase == AudioRecordPhase.RECORDING) onPauseRecording() else onResumeRecording()
                                },
                                modifier = Modifier.size(30.dp),
                            ) {
                                Icon(
                                    imageVector = if (recorder.phase == AudioRecordPhase.RECORDING) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                    contentDescription = if (recorder.phase == AudioRecordPhase.RECORDING) "Pause recording" else "Resume recording",
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                            IconButton(
                                onClick = onCancelRecording,
                                modifier = Modifier.size(30.dp),
                            ) {
                                Icon(Icons.Rounded.Close, contentDescription = "Cancel recording", modifier = Modifier.size(16.dp))
                            }
                            FilledIconButton(
                                onClick = onStopRecording,
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(Icons.Rounded.Check, contentDescription = "Finish and transcribe", modifier = Modifier.size(17.dp))
                            }
                        }
                    }
                }
            }

            // Sleek Compact Composer Bar (Plus Dialog + One-Tap Mic + Compact Pill Input + Send/Stop)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(
                    onClick = onOpenAttachmentDialog,
                    modifier = Modifier.size(38.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AddCircleOutline,
                        contentDescription = "Attach media",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                IconButton(
                    onClick = {
                        when {
                            isRecordingOrPaused -> onStopRecording()
                            !isTranscribing -> onStartRecording()
                        }
                    },
                    enabled = !isTranscribing,
                    modifier = Modifier.size(38.dp),
                ) {
                    Icon(
                        imageVector = if (isRecordingOrPaused) Icons.Rounded.Stop else Icons.Rounded.Mic,
                        contentDescription = if (isRecordingOrPaused) "Stop & transcribe" else "Voice input",
                        tint = when {
                            recorder.phase == AudioRecordPhase.RECORDING -> sc.error
                            recorder.visible -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }

                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 42.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (composerText.isEmpty()) {
                            Text(
                                text = if (modelLabel != null) "Ask $modelLabel…" else "Ask anything…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = composerText,
                            onValueChange = onUpdateText,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            maxLines = 5,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                val sc = ProviderThemeDefaults.statusColors
                if (isGenerating) {
                    FilledIconButton(
                        onClick = onStop,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = sc.errorContainer,
                            contentColor = sc.error,
                        ),
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(Icons.Rounded.Stop, contentDescription = "Stop generating")
                    }
                } else {
                    val canSend = llmReady &&
                        (composerText.isNotBlank() || pendingAttachments.isNotEmpty()) &&
                        pendingAttachments.none { it.isProcessing }
                    FilledIconButton(
                        onClick = onSend,
                        enabled = canSend,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "Send message", modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun AttachmentPickerDialog(
    capabilities: ModelCapabilities,
    onDismiss: () -> Unit,
    onCapturePhoto: () -> Unit,
    onPickImages: () -> Unit,
    onPickFiles: () -> Unit,
    onPickAudio: () -> Unit,
    onPickVideo: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Attach to Chat") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AttachmentDialogOptionRow(
                    title = "Take Photo",
                    subtitle = if (capabilities.vision) "Capture a photo with camera" else "Requires a vision-enabled model",
                    icon = Icons.Rounded.PhotoCamera,
                    enabled = capabilities.vision,
                    onClick = onCapturePhoto,
                )
                AttachmentDialogOptionRow(
                    title = "Images",
                    subtitle = if (capabilities.vision) "Visual understanding & OCR" else "Requires a vision-enabled model",
                    icon = Icons.Rounded.Image,
                    enabled = capabilities.vision,
                    onClick = onPickImages,
                )
                AttachmentDialogOptionRow(
                    title = "Audio File",
                    subtitle = if (capabilities.audio) "Direct audio or offline ASR transcription" else "Transcribe audio to editable prompt",
                    icon = Icons.Rounded.AudioFile,
                    enabled = true,
                    onClick = onPickAudio,
                )
                AttachmentDialogOptionRow(
                    title = "Video",
                    subtitle = if (capabilities.video) "Native Gemma 4 video understanding" else "Requires Gemma 4 with verified video support",
                    icon = Icons.Rounded.VideoFile,
                    enabled = capabilities.video,
                    onClick = onPickVideo,
                )
                AttachmentDialogOptionRow(
                    title = "Files & Documents",
                    subtitle = "PDF, code, markdown, JSON, text",
                    icon = Icons.AutoMirrored.Rounded.InsertDriveFile,
                    enabled = true,
                    onClick = onPickFiles,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

@Composable
private fun AttachmentDialogOptionRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        color = if (enabled) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                color = if (enabled) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(10.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(8.dp).size(20.dp),
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = if (enabled) Icons.Rounded.ChevronRight else Icons.Rounded.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun PendingAttachmentChip(
    att: ChatPendingAttachment,
    onRemove: () -> Unit,
    onTranscribe: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.widthIn(min = 190.dp, max = 270.dp),
    ) {
        Column(
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ThumbnailOrIcon(att.persisted.thumbnailPath, att.kind)
                Column(Modifier.weight(1f)) {
                    Text(
                        att.persisted.displayName,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        buildString {
                            if (att.persisted.sizeBytes > 0) append("${formatFileSize(att.persisted.sizeBytes)} · ")
                            append(att.persisted.summaryLine)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = onRemove, modifier = Modifier.size(24.dp)) {
                    Icon(Icons.Rounded.Close, "Remove attachment", Modifier.size(15.dp))
                }
            }

            if (att.isProcessing) {
                LinearProgressIndicator(progress = { att.progress }, modifier = Modifier.fillMaxWidth())
            } else if (att.kind == ChatAttachmentKind.AUDIO && att.audioTranscript.isNullOrBlank()) {
                TextButton(
                    onClick = onTranscribe,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(26.dp),
                ) {
                    Icon(Icons.Rounded.Subtitles, null, Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Transcribe Audio", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun TtsLoadConfirmationDialog(
    prompt: ChatTtsPromptState,
    onSelectAndLoad: (String) -> Unit,
    onOpenTtsSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sc = ProviderThemeDefaults.statusColors
    AlertDialog(
        onDismissRequest = { if (prompt.busyPresetId == null) onDismiss() },
        title = { Text("Load a TTS Voice Model") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "No TTS model is currently loaded. Confirm a model below (${prompt.availableRamMb} MB RAM free after reserve):",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (prompt.statusText != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text(prompt.statusText, style = MaterialTheme.typography.bodySmall)
                    }
                    if (prompt.downloadProgress != null) {
                        LinearProgressIndicator(progress = { prompt.downloadProgress }, modifier = Modifier.fillMaxWidth())
                    }
                }

                prompt.error?.let { err ->
                    Surface(color = sc.errorContainer, shape = RoundedCornerShape(8.dp)) {
                        Text(err, style = MaterialTheme.typography.bodySmall, color = sc.error, modifier = Modifier.padding(8.dp))
                    }
                }

                if (prompt.candidates.isEmpty()) {
                    Text("No compatible TTS models found. Configure voices in Models → TTS.", style = MaterialTheme.typography.bodySmall)
                } else {
                    Column(
                        modifier = Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        prompt.candidates.forEach { cand ->
                            val compatible = cand.compatibility != CompatibilityStatus.INCOMPATIBLE
                            OutlinedCard(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(cand.preset.displayName, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            buildString {
                                                append(if (cand.isInstalled) "Installed on disk" else "Needs download (${cand.preset.archiveBytes / 1_048_576} MB)")
                                                append(" · ~${cand.estimatedRamMb} MB RAM")
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (compatible) MaterialTheme.colorScheme.onSurfaceVariant else sc.error,
                                        )
                                    }
                                    FilledTonalButton(
                                        onClick = { onSelectAndLoad(cand.preset.id) },
                                        enabled = prompt.busyPresetId == null && compatible,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    ) {
                                        Text(if (cand.isInstalled) "Load & Speak" else "Download & Load", maxLines = 1)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onOpenTtsSettings, enabled = prompt.busyPresetId == null) {
                Text("Open Models → TTS")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = prompt.busyPresetId == null) {
                Text("Cancel")
            }
        },
    )
}

@Composable
internal fun RenameChatDialog(
    initialTitle: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember(initialTitle) { mutableStateOf(initialTitle) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename Conversation") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text("Title") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            Button(onClick = { onConfirm(text) }, enabled = text.isNotBlank()) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
internal fun DeleteChatDialog(
    sessionTitle: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete conversation?") },
        text = { Text("\"$sessionTitle\" and its saved attachments will be permanently removed.") },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
            ) { Text("Delete") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun EditPromptDialog(
    initialText: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember(initialText) { mutableStateOf(initialText) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit & Resubmit Prompt") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text("Prompt") },
                minLines = 3,
                maxLines = 6,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            Button(onClick = { onConfirm(text) }, enabled = text.isNotBlank()) { Text("Save & Resubmit") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SessionTuningDialog(
    systemPrompt: String,
    maxTokensOverride: Int?,
    defaultMaxTokens: Int,
    temperatureOverride: Float?,
    defaultTemperature: Float,
    onDismiss: () -> Unit,
    onApply: (String, Int?, Float?) -> Unit,
) {
    var sys by remember(systemPrompt) { mutableStateOf(systemPrompt) }
    var maxTok by remember(maxTokensOverride) { mutableStateOf(maxTokensOverride) }
    var temp by remember(temperatureOverride) { mutableStateOf(temperatureOverride ?: defaultTemperature) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Chat Instructions & Tuning") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = sys,
                    onValueChange = { sys = it },
                    label = { Text("System Prompt") },
                    minLines = 3,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("Temperature: ${String.format(Locale.US, "%.2f", temp)}", style = MaterialTheme.typography.labelLarge)
                Slider(value = temp, onValueChange = { temp = it }, valueRange = 0f..1.5f)
                Text("Max Output Override", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FilterChip(
                        selected = maxTok == null,
                        onClick = { maxTok = null },
                        label = { Text("Default (${formatTokenShort(defaultMaxTokens)})") },
                    )
                    listOf(512, 1024, 2048, 4096, 8192).forEach { v ->
                        FilterChip(
                            selected = maxTok == v,
                            onClick = { maxTok = v },
                            label = { Text(formatTokenShort(v)) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onApply(sys, maxTok, temp) }) { Text("Apply") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

private fun formatTime(epochMs: Long): String =
    DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(epochMs))

private fun formatRelativeTimestamp(epochMs: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(epochMs))

private fun formatMMSS(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    return String.format(Locale.US, "%d:%02d", totalSec / 60L, totalSec % 60L)
}

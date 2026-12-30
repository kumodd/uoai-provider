package com.uoai.provider

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.uoai.inference.ModelState
import com.uoai.provider.chat.ChatUiSession
import com.uoai.provider.presentation.ChatViewModel
import com.uoai.provider.presentation.ChatsTab
import com.uoai.provider.presentation.ClientsTab
import com.uoai.provider.presentation.DashboardViewModel
import com.uoai.provider.presentation.DeleteChatDialog
import com.uoai.provider.presentation.ModelSettingsTab
import com.uoai.provider.presentation.OverviewTab
import com.uoai.provider.presentation.PluginsTab
import com.uoai.provider.presentation.RenameChatDialog
import com.uoai.provider.presentation.SpeechSettingsScreen
import com.uoai.provider.presentation.SpeechSettingsViewModel
import com.uoai.provider.presentation.TtsSettingsScreen
import com.uoai.provider.presentation.TtsViewModel
import com.uoai.provider.presentation.UnifiedAppDrawerContent
import com.uoai.provider.presentation.VoiceCaptureEngine
import com.uoai.provider.presentation.VoicePlaygroundContent
import com.uoai.provider.ui.components.StatusPill
import com.uoai.provider.ui.theme.ProviderTheme
import com.uoai.provider.ui.theme.ProviderThemeDefaults
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

private enum class ProviderTab(val label: String, val title: String, val icon: ImageVector) {
    OVERVIEW("Overview", "UOAI Provider", Icons.Rounded.Dashboard),
    MODEL("Models", "Models", Icons.Rounded.Tune),
    CHATS("Chats", "Chats", Icons.AutoMirrored.Rounded.Chat),
    CLIENTS("Clients", "Clients", Icons.Rounded.Apps),
    PLUGINS("Plugins", "Plugins", Icons.Rounded.Extension),
}

private enum class ModelsSubTab(val label: String, val icon: ImageVector) {
    LLM("LLM", Icons.Rounded.AutoAwesome),
    SPEECH("ASR", Icons.Rounded.GraphicEq),
    TTS("TTS", Icons.Rounded.RecordVoiceOver),
}

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) {
            registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
                .launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            ProviderTheme {
                ProviderMainShell()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProviderMainShell(
    vm: DashboardViewModel = viewModel(),
    chatVm: ChatViewModel = viewModel(),
    asrVm: SpeechSettingsViewModel = viewModel(),
    ttsVm: TtsViewModel = viewModel(),
) {
    val context = LocalContext.current
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    val state by vm.state.collectAsStateWithLifecycle()
    val chatState by chatVm.state.collectAsStateWithLifecycle()
    val asrState by asrVm.state.collectAsStateWithLifecycle()
    val ttsState by ttsVm.state.collectAsStateWithLifecycle()
    val sc = ProviderThemeDefaults.statusColors
    var currentTab by rememberSaveable { mutableStateOf(ProviderTab.CHATS) }
    var modelsSubTab by rememberSaveable { mutableStateOf(ModelsSubTab.LLM) }
    var asrPlaygroundMode by rememberSaveable { mutableStateOf(false) }
    var asrLang by rememberSaveable { mutableStateOf("en,hi") }
    var pendingAsrLanguage by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingCaptureEngine by rememberSaveable { mutableStateOf(VoiceCaptureEngine.WHISPER_ASR) }
    var drawerRenameTarget by remember { mutableStateOf<ChatUiSession?>(null) }
    var drawerDeleteTarget by remember { mutableStateOf<ChatUiSession?>(null) }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(vm::import)
    }
    val chatFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        uris.forEach(chatVm::attachDocument)
    }
    val chatImagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        uris.forEach(chatVm::attachImage)
    }
    var pendingCameraPath by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingCameraUriStr by rememberSaveable { mutableStateOf<String?>(null) }
    val chatCameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { captured ->
        val uri = pendingCameraUriStr?.let(android.net.Uri::parse)
        val file = pendingCameraPath?.let(::File)
        pendingCameraUriStr = null
        pendingCameraPath = null
        if (captured && uri != null) {
            chatVm.attachImage(uri)
        } else {
            file?.delete()
        }
    }
    val launchChatCamera = {
        runCatching {
            val dir = File(context.cacheDir, "camera_captures").apply { mkdirs() }
            val file = File(dir, "cam_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            pendingCameraPath = file.absolutePath
            pendingCameraUriStr = uri.toString()
            chatCameraLauncher.launch(uri)
        }.onFailure {
            pendingCameraPath?.let { File(it).delete() }
            pendingCameraPath = null
            pendingCameraUriStr = null
            chatVm.reportUiError("Unable to open camera app on this device.")
        }
        Unit
    }
    val chatAudioPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(chatVm::attachAudioFile)
    }
    val chatVideoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(chatVm::attachVideo)
    }
    val chatMicPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            chatVm.startRecording()
        } else {
            chatVm.reportMicPermissionDenied()
        }
    }
    val audioPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { asrVm.runAudioFile(it, pendingAsrLanguage, pendingCaptureEngine) }
    }
    val ttsCloneRefPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(ttsVm::loadReferenceWavUri)
    }
    val ttsExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        uri?.let(ttsVm::exportToUri)
    }
    val ttsSaveRecordedLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        uri?.let(ttsVm::exportRecordedVoiceToUri)
    }
    val ttsMicPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            ttsVm.startVoiceRecording()
        } else {
            ttsVm.reportMicPermissionDenied()
        }
    }
    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            asrVm.startRecording(pendingAsrLanguage, pendingCaptureEngine)
        } else {
            asrVm.reportMicPermissionDenied()
        }
    }

    drawerRenameTarget?.let { target ->
        RenameChatDialog(
            initialTitle = target.title,
            onDismiss = { drawerRenameTarget = null },
            onConfirm = { newTitle ->
                chatVm.renameChat(target.id, newTitle)
                drawerRenameTarget = null
            },
        )
    }

    drawerDeleteTarget?.let { target ->
        DeleteChatDialog(
            sessionTitle = target.title,
            onDismiss = { drawerDeleteTarget = null },
            onConfirm = {
                chatVm.deleteChat(target.id)
                drawerDeleteTarget = null
            },
        )
    }

    BackHandler(enabled = drawerState.isOpen) {
        scope.launch { drawerState.close() }
    }
    BackHandler(enabled = !drawerState.isOpen && currentTab != ProviderTab.CHATS) {
        currentTab = ProviderTab.CHATS
    }

    val drawerBody: @Composable (closeOnNav: Boolean) -> Unit = { closeOnNav ->
        val closeDrawer = { if (closeOnNav) scope.launch { drawerState.close() } }
        val llmReady = state.model.state == ModelState.READY || state.model.state == ModelState.GENERATING
        UnifiedAppDrawerContent(
            sessions = chatState.sessions,
            activeSessionId = chatState.activeSession?.id,
            searchQuery = chatState.searchQuery,
            currentSection = when (currentTab) {
                ProviderTab.CHATS -> "chats"
                ProviderTab.OVERVIEW -> "overview"
                ProviderTab.MODEL -> "models"
                ProviderTab.CLIENTS -> "clients"
                ProviderTab.PLUGINS -> "plugins"
            },
            apiServerRunning = state.apiServerRunning,
            modelReady = llmReady,
            modelInstalled = state.modelInstalled,
            modelName = state.model.model?.name,
            pendingClients = state.pendingClients,
            onUpdateSearch = chatVm::updateSearchQuery,
            onNewChat = {
                chatVm.createNewChat()
                currentTab = ProviderTab.CHATS
                closeDrawer()
            },
            onSelectChat = { id ->
                chatVm.selectChat(id)
                currentTab = ProviderTab.CHATS
                closeDrawer()
            },
            onRenameChat = { drawerRenameTarget = it },
            onDeleteChat = { drawerDeleteTarget = it },
            onClearCurrentChat = {
                chatVm.clearCurrentChat()
                currentTab = ProviderTab.CHATS
                closeDrawer()
            },
            onOpenModels = {
                currentTab = ProviderTab.MODEL
                closeDrawer()
            },
            onOpenOverview = {
                currentTab = ProviderTab.OVERVIEW
                closeDrawer()
            },
            onOpenClients = {
                currentTab = ProviderTab.CLIENTS
                closeDrawer()
            },
            onOpenPlugins = {
                currentTab = ProviderTab.PLUGINS
                closeDrawer()
            },
        )
    }

    val sectionHost: @Composable (isWide: Boolean) -> Unit = { isWide ->
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                if (currentTab != ProviderTab.CHATS) {
                    TopAppBar(
                        navigationIcon = {
                            if (!isWide) {
                                IconButton(onClick = { scope.launch { drawerState.open() } }) {
                                    Icon(Icons.Rounded.Menu, contentDescription = "Open navigation drawer")
                                }
                            }
                        },
                        title = { Text(currentTab.title, style = MaterialTheme.typography.titleLarge) },
                        actions = {
                            StatusPill(
                                text = if (state.apiServerRunning) "127.0.0.1:8765" else "Stopped",
                                dotColor = if (state.apiServerRunning) sc.ready else sc.neutral,
                                onClick = {
                                    if (currentTab == ProviderTab.OVERVIEW) {
                                        if (state.apiServerRunning) vm.stopServer() else vm.startServer()
                                    } else {
                                        currentTab = ProviderTab.OVERVIEW
                                    }
                                },
                                modifier = Modifier.padding(end = 4.dp),
                            )
                            IconButton(onClick = { currentTab = ProviderTab.CHATS }) {
                                Icon(Icons.AutoMirrored.Rounded.Chat, contentDescription = "Back to Chat")
                            }
                        },
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.background,
                            scrolledContainerColor = MaterialTheme.colorScheme.surface,
                        ),
                    )
                }
            },
        ) { innerPadding ->
            val contentModifier = Modifier.padding(innerPadding).consumeWindowInsets(innerPadding)
            when (currentTab) {
            ProviderTab.OVERVIEW -> OverviewTab(
                state = state,
                asrState = asrState,
                ttsState = ttsState,
                onStartServer = vm::startServer,
                onStopServer = vm::stopServer,
                onLoadModel = vm::load,
                onUnloadModel = vm::unload,
                onCancelDownload = vm::cancelDownload,
                onLoadAsrModel = { asrVm.loadModel(null) },
                onUnloadAsrModel = asrVm::unloadModel,
                onCancelAsrDownload = asrVm::cancelDownload,
                onCancelTtsDownload = ttsVm::cancelDownload,
                onOpenModelTab = {
                    modelsSubTab = ModelsSubTab.LLM
                    currentTab = ProviderTab.MODEL
                },
                onOpenSpeechTab = {
                    modelsSubTab = ModelsSubTab.SPEECH
                    asrPlaygroundMode = false
                    currentTab = ProviderTab.MODEL
                },
                onOpenTtsTab = {
                    modelsSubTab = ModelsSubTab.TTS
                    currentTab = ProviderTab.MODEL
                },
                onOpenClientsTab = { currentTab = ProviderTab.CLIENTS },
                onOpenChatTab = { currentTab = ProviderTab.CHATS },
                modifier = contentModifier,
            )
            ProviderTab.MODEL -> Column(modifier = contentModifier) {
                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                ) {
                    val tabs = ModelsSubTab.entries
                    tabs.forEachIndexed { idx, sub ->
                        SegmentedButton(
                            selected = modelsSubTab == sub,
                            onClick = { modelsSubTab = sub },
                            shape = SegmentedButtonDefaults.itemShape(index = idx, count = tabs.size),
                            icon = {
                                SegmentedButtonDefaults.Icon(active = modelsSubTab == sub) {
                                    Icon(sub.icon, contentDescription = null, modifier = Modifier.padding(1.dp))
                                }
                            },
                        ) {
                            Text(sub.label, maxLines = 1)
                        }
                    }
                }
                when (modelsSubTab) {
                    ModelsSubTab.LLM -> ModelSettingsTab(
                        state = state,
                        onUpdateContextWindow = vm::updateContextWindow,
                        onUpdateMaxOutputTokens = vm::updateMaxOutputTokens,
                        onUpdateTemperature = vm::updateTemperature,
                        onUpdateTopP = vm::updateTopP,
                        onUpdateTopK = vm::updateTopK,
                        onUpdateBackend = vm::updateBackend,
                        onUpdateHuggingFaceSource = vm::updateHuggingFaceSource,
                        onResetSettings = vm::resetSettings,
                        onLoad = vm::load,
                        onReload = vm::reloadModel,
                        onUnload = vm::unload,
                        onDeleteModel = vm::deleteModel,
                        onSelectLocalModel = vm::selectLocalModel,
                        onSaveToken = vm::saveToken,
                        onClearToken = vm::clearToken,
                        onDownload = vm::download,
                        onCancelDownload = vm::cancelDownload,
                        onImport = { picker.launch(arrayOf("*/*")) },
                    )
                    ModelsSubTab.SPEECH -> Column(modifier = Modifier.fillMaxSize()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = !asrPlaygroundMode,
                                onClick = { asrPlaygroundMode = false },
                                label = { Text("Engines") },
                            )
                            FilterChip(
                                selected = asrPlaygroundMode,
                                onClick = { asrPlaygroundMode = true },
                                label = { Text("Voice Lab") },
                            )
                        }
                        if (asrPlaygroundMode) {
                            val llmReady = state.model.state == ModelState.READY || state.model.state == ModelState.GENERATING
                            val llmBusy = state.model.state in setOf(
                                ModelState.LOADING, ModelState.DOWNLOADING, ModelState.VERIFYING, ModelState.UNLOADING,
                            )
                            VoicePlaygroundContent(
                                state = state,
                                asrState = asrState,
                                liveMeterFlow = asrVm.liveMeter,
                                asrLang = asrLang,
                                llmReady = llmReady,
                                llmBusy = llmBusy,
                                onSelectLanguage = { asrLang = it },
                                onLoadModel = vm::load,
                                onLoadAsrModel = { asrVm.loadModel(null) },
                                onDownloadHinglishModel = asrVm::downloadHinglishModel,
                                onCancelHinglishDownload = asrVm::cancelHinglishDownload,
                                onUpdateOutputScript = asrVm::updateOutputScript,
                                onStartEngineRecording = { lang, engine ->
                                    pendingAsrLanguage = lang
                                    pendingCaptureEngine = engine
                                    val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                                        PackageManager.PERMISSION_GRANTED
                                    if (hasPerm) {
                                        asrVm.startRecording(lang, engine)
                                    } else {
                                        micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    }
                                },
                                onStopRecordingAndTranscribe = { lang -> asrVm.stopRecordingAndTranscribe(lang) },
                                onDiscardRecording = asrVm::discardRecording,
                                onPickAudioForEngine = { lang, engine ->
                                    pendingAsrLanguage = lang
                                    pendingCaptureEngine = engine
                                    audioPicker.launch(arrayOf("audio/*", "*/*"))
                                },
                                onCancelAsrTest = asrVm::cancelAudioTest,
                                onClearAsrTest = asrVm::clearAudioTest,
                                onUnlockAsrLanguage = asrVm::unlockSessionLanguage,
                                onToggleAutoEnhance = asrVm::setAutoEnhance,
                                onEnhanceTranscript = { asrVm.enhanceTranscript() },
                                onCancelEnhance = asrVm::cancelEnhancement,
                                onToggleCompareEngine = asrVm::toggleCompareEngine,
                                onUpdateCompareGroundTruth = asrVm::updateCompareGroundTruth,
                                onCopy = { clipboard.setText(AnnotatedString(it)) },
                                onOpenAsrSettings = { asrPlaygroundMode = false },
                                onOpenLlmModels = {
                                    modelsSubTab = ModelsSubTab.LLM
                                    currentTab = ProviderTab.MODEL
                                },
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                            )
                        } else {
                            SpeechSettingsScreen(
                                state = asrState,
                                onDownloadProfile = asrVm::downloadProfile,
                                onCancelDownload = asrVm::cancelDownload,
                                onSelectProfile = asrVm::selectProfile,
                                onLoadModel = asrVm::loadModel,
                                onUnloadModel = asrVm::unloadModel,
                                onDeleteProfile = asrVm::deleteProfile,
                                onSelectEngine = asrVm::selectAsrEngine,
                                onUpdateOutputScript = asrVm::updateOutputScript,
                                onDownloadHinglishModel = asrVm::downloadHinglishModel,
                                onCancelHinglishDownload = asrVm::cancelHinglishDownload,
                                onLoadHinglishModel = asrVm::loadHinglishModel,
                                onUnloadHinglishModel = asrVm::unloadHinglishModel,
                                onDeleteHinglishModel = asrVm::deleteHinglishModel,
                                onDownloadTinyAsrPack = asrVm::downloadTinyAsrPack,
                                onCancelTinyAsrDownload = asrVm::cancelTinyAsrDownload,
                                onLoadTinyAsrPack = asrVm::loadTinyAsrPack,
                                onUnloadTinyAsr = asrVm::unloadTinyAsr,
                                onDeleteTinyAsrPack = asrVm::deleteTinyAsrPack,
                                onUpsertExternalProvider = asrVm::upsertExternalProvider,
                                onToggleExternalProvider = asrVm::setExternalProviderEnabled,
                                onDeleteExternalProvider = asrVm::deleteExternalProvider,
                                onUpdateLanguage = asrVm::updateLanguage,
                                onUpdateTranslateToEnglish = asrVm::updateTranslateToEnglish,
                                onUpdateAutoLoad = asrVm::updateAutoLoad,
                                onUpdateIdleUnloadTimeout = asrVm::updateIdleUnloadTimeout,
                                onUpdateCoexistencePolicy = asrVm::updateCoexistencePolicy,
                                onUpdateMaxThreads = asrVm::updateMaxThreads,
                                onClearTempCache = asrVm::clearTempAudioCache,
                            )
                        }
                    }
                    ModelsSubTab.TTS -> TtsSettingsScreen(
                        state = ttsState,
                        onRefreshHardware = ttsVm::refreshHardwareAndRecommendation,
                        onSelectFamily = ttsVm::selectFamily,
                        onSelectPrecision = ttsVm::selectPrecision,
                        onToggleSamplePreview = ttsVm::toggleSamplePreview,
                        onToggleMemoryOverride = ttsVm::setMemoryOverride,
                        onDownload = ttsVm::downloadSelected,
                        onCancelDownload = ttsVm::cancelDownload,
                        onLoad = ttsVm::loadSelected,
                        onUnload = ttsVm::unload,
                        onDelete = ttsVm::deleteSelected,
                        onSelectLanguage = ttsVm::selectLanguage,
                        onSelectVoice = ttsVm::selectVoice,
                        onUpdateSpeed = ttsVm::updateSpeed,
                        onUpdateSampleRate = ttsVm::updateSampleRate,
                        onUpdateFormat = ttsVm::updateOutputFormat,
                        onUpdateInputText = ttsVm::updateInputText,
                        onUpdateRecordPromptText = ttsVm::updateRecordPromptText,
                        onSyncRecordPromptWithSpeakText = ttsVm::syncRecordPromptWithSpeakText,
                        onStartVoiceRecording = {
                            val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                                PackageManager.PERMISSION_GRANTED
                            if (hasPerm) {
                                ttsVm.startVoiceRecording()
                            } else {
                                ttsMicPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        },
                        onStopVoiceRecording = ttsVm::stopVoiceRecording,
                        onReplayRecordedVoice = ttsVm::replayRecordedVoice,
                        onSaveRecordedVoice = { ttsSaveRecordedLauncher.launch("uoai-recorded-voice.wav") },
                        onPickReferenceAudio = { ttsCloneRefPicker.launch(arrayOf("audio/wav", "audio/x-wav", "*/*")) },
                        onClearReferenceAudio = ttsVm::clearReferenceAudio,
                        onSpeakStream = { ttsVm.synthesizeAndPlay(streamPlayback = true) },
                        onStopOrCancel = ttsVm::cancelSynthesisOrPlayback,
                        onReplay = ttsVm::replayLastAudio,
                        onExport = {
                            val ext = ttsState.outputFormat.extension
                            ttsExportLauncher.launch("uoai-tts-${ttsState.status.selectedPreset.id}.$ext")
                        },
                        onRunBenchmarks = ttsVm::runBenchmarks,
                    )
                }
            }
            ProviderTab.CHATS -> ChatsTab(
                chatState = chatState,
                dashboardState = state,
                onSelectLocalModel = vm::selectLocalModel,
                onLoadModel = vm::load,
                onUnloadModel = vm::unload,
                onOpenModelsTab = {
                    modelsSubTab = ModelsSubTab.LLM
                    currentTab = ProviderTab.MODEL
                },
                onOpenTtsTab = {
                    modelsSubTab = ModelsSubTab.TTS
                    currentTab = ProviderTab.MODEL
                },
                onNewChat = chatVm::createNewChat,
                onSelectChat = chatVm::selectChat,
                onRenameChat = chatVm::renameChat,
                onDeleteChat = chatVm::deleteChat,
                onClearChat = chatVm::clearCurrentChat,
                onUpdateSearchQuery = chatVm::updateSearchQuery,
                onUpdateComposerText = chatVm::updateComposerText,
                onSendMessage = chatVm::sendMessage,
                onStopGeneration = chatVm::stopGeneration,
                onRegenerateResponse = chatVm::regenerateResponse,
                onEditAndResubmit = chatVm::editAndResubmit,
                onUpdateSystemPrompt = chatVm::updateSystemPrompt,
                onUpdateGenerationOverrides = chatVm::updateGenerationOverrides,
                onPickFiles = { chatFilePicker.launch(arrayOf("*/*")) },
                onPickImages = { chatImagePicker.launch(arrayOf("image/*")) },
                onCapturePhoto = launchChatCamera,
                onPickAudio = { chatAudioPicker.launch(arrayOf("audio/*")) },
                onPickVideo = { chatVideoPicker.launch(arrayOf("video/*")) },
                onDropUris = chatVm::handleDroppedUris,
                onRemoveAttachment = chatVm::removeAttachment,
                onTranscribeAudioAttachment = chatVm::transcribeAudioAttachment,
                onStartRecording = {
                    val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED
                    if (hasPerm) {
                        chatVm.startRecording()
                    } else {
                        chatMicPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                },
                onPauseRecording = chatVm::pauseRecording,
                onResumeRecording = chatVm::resumeRecording,
                onStopRecording = chatVm::stopRecording,
                onCancelRecording = chatVm::cancelRecording,
                onToggleMessageTts = chatVm::toggleMessageTts,
                onStopTtsPlayback = chatVm::stopTtsPlayback,
                onConfirmLoadTtsCandidate = chatVm::confirmAndLoadTtsCandidate,
                onDismissTtsPrompt = chatVm::dismissTtsPrompt,
                onDismissError = chatVm::dismissError,
                showHistoryButton = !isWide,
                onOpenDrawer = { scope.launch { drawerState.open() } },
                modifier = contentModifier,
            )
            ProviderTab.CLIENTS -> ClientsTab(modifier = contentModifier)
            ProviderTab.PLUGINS -> PluginsTab(modifier = contentModifier)
            }
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isWide = maxWidth >= 720.dp
        if (isWide) {
            Row(Modifier.fillMaxSize()) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.width(284.dp).fillMaxHeight(),
                ) {
                    drawerBody(false)
                }
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    sectionHost(true)
                }
            }
        } else {
            ModalNavigationDrawer(
                drawerState = drawerState,
                drawerContent = {
                    ModalDrawerSheet(modifier = Modifier.width(304.dp)) {
                        drawerBody(true)
                    }
                },
            ) {
                sectionHost(false)
            }
        }
    }
}

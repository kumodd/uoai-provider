package com.uoai.provider.presentation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.uoai.asr.AsrModelState
import com.uoai.inference.ModelState
import com.uoai.inference.RequestStatus
import com.uoai.provider.ui.components.*
import com.uoai.provider.ui.theme.ProviderThemeDefaults
import com.uoai.tts.TtsModelLifecycleState
import java.text.DateFormat
import java.util.Date
import java.util.Locale

@Composable
fun OverviewTab(
    state: DashboardUiState,
    asrState: SpeechSettingsUiState = SpeechSettingsUiState(),
    ttsState: TtsUiState = TtsUiState(),
    onStartServer: () -> Unit,
    onStopServer: () -> Unit,
    onLoadModel: () -> Unit,
    onUnloadModel: () -> Unit,
    onCancelDownload: () -> Unit = {},
    onLoadAsrModel: () -> Unit = {},
    onUnloadAsrModel: () -> Unit = {},
    onCancelAsrDownload: () -> Unit = {},
    onCancelTtsDownload: () -> Unit = {},
    onOpenModelTab: () -> Unit,
    onOpenSpeechTab: () -> Unit = {},
    onOpenTtsTab: () -> Unit = {},
    onOpenClientsTab: () -> Unit,
    onOpenChatTab: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val sc = ProviderThemeDefaults.statusColors
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    val modelState = state.model.state
    val llmBusy = modelState in setOf(
        ModelState.DOWNLOADING, ModelState.VERIFYING, ModelState.LOADING, ModelState.UNLOADING, ModelState.GENERATING,
    )
    val activeCtx = state.model.loadedConfig?.contextWindowTokens ?: state.settings.contextWindowTokens
    val activeBackend = state.model.loadedConfig?.preferredBackend ?: state.settings.preferredBackend

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 1. Hero Card: Local API Server & Quick Workspace Launch
        OutlinedCard(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Local AI Server", style = MaterialTheme.typography.titleMedium)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                "http://127.0.0.1:8765/v1",
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.primary,
                            )
                            IconButton(
                                onClick = { clipboard.setText(AnnotatedString("http://127.0.0.1:8765/v1")) },
                                modifier = Modifier.size(24.dp),
                            ) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy endpoint", modifier = Modifier.size(14.dp))
                            }
                        }
                    }
                    Text(
                        text = if (state.running != null) "1 active" else "Idle",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (state.running != null) sc.ready else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                state.serverError?.let {
                    Surface(color = sc.errorContainer, shape = MaterialTheme.shapes.small) {
                        Text(
                            it,
                            color = sc.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                        )
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val btnPad = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                    if (!state.apiServerRunning) {
                        Button(
                            onClick = onStartServer,
                            modifier = Modifier.weight(1f).height(42.dp),
                            contentPadding = btnPad,
                        ) {
                            Icon(Icons.Rounded.PlayArrow, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Start API", maxLines = 1, softWrap = false)
                        }
                    } else {
                        FilledTonalButton(
                            onClick = onStopServer,
                            modifier = Modifier.weight(1f).height(42.dp),
                            contentPadding = btnPad,
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = sc.errorContainer,
                                contentColor = sc.error,
                            ),
                        ) {
                            Icon(Icons.Rounded.Stop, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Stop API", maxLines = 1, softWrap = false)
                        }
                    }

                    FilledTonalButton(
                        onClick = onOpenChatTab,
                        modifier = Modifier.weight(1f).height(42.dp),
                        contentPadding = btnPad,
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.Chat, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Open Chats", maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        // 2. Concise 2-Tile Telemetry Strip
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MetricTile(
                icon = Icons.Rounded.Memory,
                label = "System RAM",
                value = formatOverviewGb(state.memory.deviceAvailMb) + " free",
                subtitle = "${formatOverviewGb(state.memory.deviceTotalMb)} total · App ${state.memory.nativeHeapMb} MB",
                accent = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                icon = Icons.Rounded.Apps,
                label = "Clients & Queue",
                value = "${state.registeredClients} active",
                subtitle = if (state.pendingClients > 0) {
                    "${state.pendingClients} pending · ${state.queued} queued"
                } else {
                    "${state.queued} queued"
                },
                accent = if (state.pendingClients > 0) sc.warning else MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
                onClick = onOpenClientsTab,
            )
        }

        // 3. Unified AI Engines Card (LLM, ASR, TTS) — Direct one-tap navigation + quick Load/Unload
        SectionCard(
            title = "AI Engines",
            icon = Icons.Rounded.Hub,
            subtitle = "Tap any engine to configure or switch weights",
        ) {
            // LLM Engine Row
            val llmBadgeColor = when {
                modelState == ModelState.READY || modelState == ModelState.GENERATING -> sc.ready
                modelState == ModelState.ERROR -> sc.error
                llmBusy -> sc.warning
                else -> sc.neutral
            }
            val llmBadgeText = when {
                modelState == ModelState.NOT_INSTALLED && state.modelInstalled -> "Installed"
                else -> modelState.name
            }
            val llmSubtitle = state.model.model?.let {
                "${it.name} · ${formatFileSize(it.fileSizeBytes)} · ${formatTokenShort(activeCtx)} · $activeBackend"
            } ?: "Gemma 4 & Qwen open weights"
            val llmActionLabel = when {
                modelState == ModelState.DOWNLOADING -> "Cancel"
                modelState == ModelState.READY -> "Unload"
                modelState == ModelState.NOT_INSTALLED && state.modelInstalled -> "Load"
                modelState == ModelState.ERROR && state.modelInstalled -> "Load"
                else -> null
            }
            OverviewEngineRow(
                icon = Icons.Rounded.AutoAwesome,
                title = "Language Model (LLM)",
                subtitle = llmSubtitle,
                badgeText = llmBadgeText,
                badgeColor = llmBadgeColor,
                progress = if (modelState == ModelState.DOWNLOADING || llmBusy) state.model.loadProgress else null,
                showIndeterminate = (modelState == ModelState.DOWNLOADING && state.model.loadProgress == null) ||
                    (llmBusy && modelState != ModelState.DOWNLOADING),
                errorText = state.model.errorMessage,
                warningText = if (state.requiresReload) {
                    "Settings changed (${formatTokenShort(state.settings.contextWindowTokens)} ctx). Tap to reload."
                } else null,
                actionLabel = llmActionLabel,
                onAction = {
                    when {
                        modelState == ModelState.DOWNLOADING -> onCancelDownload()
                        modelState == ModelState.READY -> onUnloadModel()
                        else -> onLoadModel()
                    }
                },
                onRowClick = onOpenModelTab,
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // Speech Recognition (ASR) Row
            val asrStatus = asrState.status
            val asrBusy = asrStatus.state in setOf(
                AsrModelState.DOWNLOADING, AsrModelState.VERIFYING, AsrModelState.LOADING, AsrModelState.UNLOADING, AsrModelState.TRANSCRIBING,
            )
            val asrBadgeColor = when (asrStatus.state) {
                AsrModelState.READY, AsrModelState.TRANSCRIBING -> sc.ready
                AsrModelState.ERROR -> sc.error
                AsrModelState.DOWNLOADING, AsrModelState.VERIFYING, AsrModelState.LOADING, AsrModelState.UNLOADING -> sc.warning
                AsrModelState.INSTALLED, AsrModelState.NOT_INSTALLED -> sc.neutral
            }
            val asrActionLabel = when {
                asrStatus.downloadingProfile != null -> "Cancel"
                asrStatus.isLoaded -> "Unload"
                asrStatus.isSelectedInstalled && !asrBusy -> "Load"
                else -> null
            }
            OverviewEngineRow(
                icon = Icons.Rounded.GraphicEq,
                title = "Speech (ASR)",
                subtitle = "${asrStatus.activePreset.displayName} · Lang: ${asrState.settings.defaultLanguage}",
                badgeText = asrStatus.state.name,
                badgeColor = asrBadgeColor,
                progress = if (asrStatus.downloadingProfile != null) asrStatus.downloadProgress else null,
                showIndeterminate = (asrStatus.downloadingProfile != null && asrStatus.downloadProgress == null) ||
                    (asrBusy && asrStatus.downloadingProfile == null),
                errorText = asrStatus.errorMessage,
                warningText = null,
                actionLabel = asrActionLabel,
                onAction = {
                    when {
                        asrStatus.downloadingProfile != null -> onCancelAsrDownload()
                        asrStatus.isLoaded -> onUnloadAsrModel()
                        else -> onLoadAsrModel()
                    }
                },
                onRowClick = onOpenSpeechTab,
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // Text-to-Speech (TTS) Row
            val ttsSt = ttsState.status
            val ttsBusy = ttsSt.state in setOf(
                TtsModelLifecycleState.DOWNLOADING,
                TtsModelLifecycleState.VERIFYING,
                TtsModelLifecycleState.EXTRACTING,
                TtsModelLifecycleState.LOADING,
                TtsModelLifecycleState.UNLOADING,
            )
            val ttsBadgeColor = when (ttsSt.state) {
                TtsModelLifecycleState.READY -> sc.ready
                TtsModelLifecycleState.ERROR -> sc.error
                TtsModelLifecycleState.DOWNLOADING,
                TtsModelLifecycleState.VERIFYING,
                TtsModelLifecycleState.EXTRACTING,
                TtsModelLifecycleState.LOADING,
                TtsModelLifecycleState.UNLOADING,
                -> sc.warning
                else -> sc.neutral
            }
            OverviewEngineRow(
                icon = Icons.Rounded.RecordVoiceOver,
                title = "Voice (TTS)",
                subtitle = ttsSt.loadedPreset?.displayName ?: ttsSt.selectedPreset.displayName,
                badgeText = ttsSt.state.name,
                badgeColor = ttsBadgeColor,
                progress = if (ttsSt.state == TtsModelLifecycleState.DOWNLOADING) ttsSt.downloadProgress else null,
                showIndeterminate = ttsBusy && ttsSt.downloadProgress == null,
                errorText = ttsSt.errorMessage,
                warningText = null,
                actionLabel = if (ttsSt.state == TtsModelLifecycleState.DOWNLOADING) "Cancel" else null,
                onAction = onCancelTtsDownload,
                onRowClick = onOpenTtsTab,
            )
        }

        // 4. Compact Recent Activity Card
        SectionCard(
            title = "Recent Activity",
            icon = Icons.Rounded.History,
            subtitle = "Metadata only · prompts never stored for API clients",
        ) {
            if (state.recent.isEmpty()) {
                Text(
                    "No external client requests in this session.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    state.recent.take(5).forEach { rec ->
                        val color = when (rec.status) {
                            RequestStatus.COMPLETED -> sc.ready
                            RequestStatus.RUNNING, RequestStatus.QUEUED -> sc.warning
                            RequestStatus.FAILED -> sc.error
                            RequestStatus.CANCELLED -> sc.neutral
                        }
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        "${rec.clientId.take(10)} · …${rec.requestId.takeLast(6)}",
                                        style = MaterialTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(rec.createdAt))
                                    Text(
                                        rec.error?.let { "$time · $it" } ?: "$time · ${rec.modelId}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (rec.status == RequestStatus.FAILED) sc.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                StatusPill(rec.status.name, color)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OverviewEngineRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    badgeText: String,
    badgeColor: Color,
    progress: Float?,
    showIndeterminate: Boolean,
    errorText: String?,
    warningText: String?,
    actionLabel: String?,
    onAction: () -> Unit,
    onRowClick: () -> Unit,
) {
    val sc = ProviderThemeDefaults.statusColors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onRowClick)
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            StatusPill(badgeText, badgeColor)
            if (actionLabel != null) {
                TextButton(
                    onClick = onAction,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.height(30.dp),
                ) {
                    Text(actionLabel, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
            } else {
                Icon(Icons.Rounded.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
            }
        }
        if (progress != null) {
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        } else if (showIndeterminate) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        warningText?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = sc.warning)
        }
        errorText?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = sc.error, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun formatOverviewGb(mb: Long): String = if (mb >= 1024L) {
    String.format(Locale.US, "%.1f GB", mb / 1024.0)
} else {
    "$mb MB"
}

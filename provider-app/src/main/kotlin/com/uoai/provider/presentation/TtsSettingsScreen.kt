package com.uoai.provider.presentation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.uoai.provider.ui.components.SectionCard
import com.uoai.provider.ui.components.StatusPill
import com.uoai.provider.ui.components.formatFileSize
import com.uoai.provider.ui.theme.ProviderThemeDefaults
import com.uoai.tts.TtsModelCatalog
import com.uoai.tts.TtsModelLifecycleState
import com.uoai.tts.TtsPrecision
import com.uoai.tts.audio.TtsAudioFormat
import com.uoai.tts.audio.TtsSampleRateOption
import com.uoai.tts.hardware.CompatibilityStatus

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TtsSettingsScreen(
    state: TtsUiState,
    onRefreshHardware: () -> Unit,
    onSelectFamily: (String) -> Unit,
    onSelectPrecision: (TtsPrecision) -> Unit,
    onToggleSamplePreview: (String) -> Unit,
    onToggleMemoryOverride: (Boolean) -> Unit,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onLoad: () -> Unit,
    onUnload: () -> Unit,
    onDelete: () -> Unit,
    onSelectLanguage: (String) -> Unit,
    onSelectVoice: (Int) -> Unit,
    onUpdateSpeed: (Float) -> Unit,
    onUpdateSampleRate: (TtsSampleRateOption) -> Unit,
    onUpdateFormat: (TtsAudioFormat) -> Unit,
    onUpdateInputText: (String) -> Unit,
    onUpdateRecordPromptText: (String) -> Unit,
    onSyncRecordPromptWithSpeakText: () -> Unit,
    onStartVoiceRecording: () -> Unit,
    onStopVoiceRecording: () -> Unit,
    onReplayRecordedVoice: () -> Unit,
    onSaveRecordedVoice: () -> Unit,
    onPickReferenceAudio: () -> Unit,
    onClearReferenceAudio: () -> Unit,
    onSpeakStream: () -> Unit,
    onStopOrCancel: () -> Unit,
    onReplay: () -> Unit,
    onExport: () -> Unit,
    onRunBenchmarks: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sc = ProviderThemeDefaults.statusColors
    val st = state.status
    val selected = st.selectedPreset
    val loaded = st.loadedPreset
    val activePreset = loaded ?: selected
    val installedSelected = st.isInstalled(selected.id)
    val downloading = st.state == TtsModelLifecycleState.DOWNLOADING ||
        st.state == TtsModelLifecycleState.VERIFYING ||
        st.state == TtsModelLifecycleState.EXTRACTING
    val busyModelOp = st.state == TtsModelLifecycleState.LOADING || st.state == TtsModelLifecycleState.UNLOADING

    var showHardwareDetails by remember { mutableStateOf(false) }
    var showVoiceBrowser by remember { mutableStateOf(false) }
    var showMemoryBreakdown by remember { mutableStateOf(false) }
    var showAudioOptions by remember { mutableStateOf(false) }
    var showVoiceRecorder by remember { mutableStateOf(false) }
    var showBenchmarkDetails by remember { mutableStateOf(false) }

    val badgeColor = when (st.state) {
        TtsModelLifecycleState.READY -> sc.ready
        TtsModelLifecycleState.ERROR -> sc.error
        TtsModelLifecycleState.DOWNLOADING,
        TtsModelLifecycleState.VERIFYING,
        TtsModelLifecycleState.EXTRACTING,
        TtsModelLifecycleState.LOADING,
        TtsModelLifecycleState.UNLOADING,
        -> sc.warning
        TtsModelLifecycleState.INSTALLED, TtsModelLifecycleState.NOT_INSTALLED -> sc.neutral
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Compact Status + Hardware Summary Card
        val hw = state.hardware
        OutlinedCard(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = loaded?.displayName ?: "No TTS Model Loaded",
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = loaded?.let {
                                "${it.nativeSampleRateHz / 1000.0} kHz · ${it.precision.label} · Cache ${formatFileSize(st.totalCacheBytes())}"
                            } ?: "Preview any voice below, then download a build.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    StatusPill(st.state.name, badgeColor)
                }

                if (hw != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    modifier = Modifier.weight(1f),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(Icons.Rounded.Memory, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                        Text(
                                            text = "RAM ${formatGb(hw.availableSystemRamMb)} / ${formatGb(hw.totalSystemRamMb)} free",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = if (hw.dedicatedVramTotalMb != null) {
                                                "${hw.gpuName.ifBlank { "GPU" }} · VRAM ${formatGb(hw.dedicatedVramAvailableMb ?: 0L)}"
                                            } else {
                                                "${if (hw.gpuAvailable) "Unified GPU" else hw.cpuArchitecture} · No VRAM"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(onClick = onRefreshHardware, modifier = Modifier.size(28.dp)) {
                                        Icon(Icons.Rounded.Refresh, "Refresh hardware", Modifier.size(16.dp))
                                    }
                                    TextButton(
                                        onClick = { showHardwareDetails = !showHardwareDetails },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier.height(28.dp),
                                    ) {
                                        Text(if (showHardwareDetails) "Hide" else "Hardware", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                            AnimatedVisibility(visible = showHardwareDetails) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                    InfoLine("System RAM", "${formatGb(hw.totalSystemRamMb)} total / ${formatGb(hw.availableSystemRamMb)} free (${formatGb(hw.usedSystemRamMb)} used)")
                                    InfoLine("GPU / VRAM", if (hw.gpuAvailable) "${hw.gpuName} · No dedicated VRAM" else "Unavailable")
                                    InfoLine("CPU / Backend", "${hw.cpuArchitecture} · ${hw.activeExecutionBackend}")
                                    InfoLine("App Memory", "${hw.processRssMb} MB RSS · ${hw.nativeHeapAllocatedMb} MB native")
                                }
                            }
                        }
                    }
                }

                if (downloading) {
                    val p = st.downloadProgress
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = when (st.state) {
                                TtsModelLifecycleState.VERIFYING -> "Verifying SHA-256…"
                                TtsModelLifecycleState.EXTRACTING -> "Extracting weights…"
                                else -> "Downloading ${selected.displayName}" + (p?.let { " · ${(it * 100).toInt()}%" } ?: "…")
                            },
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (st.state == TtsModelLifecycleState.DOWNLOADING) {
                            TextButton(
                                onClick = onCancelDownload,
                                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) { Text("Cancel") }
                        }
                    }
                    if (p != null && st.state == TtsModelLifecycleState.DOWNLOADING) {
                        LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }

                (state.errorBanner ?: st.errorMessage)?.let { err ->
                    Surface(color = sc.errorContainer, shape = MaterialTheme.shapes.small) {
                        Text(err, color = sc.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(10.dp))
                    }
                }
                state.actionMessage?.let { msg ->
                    Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.small) {
                        Text(msg, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(10.dp))
                    }
                }
            }
        }

        // 2. Voice Picker + Sample Preview + Compatibility & Download/Load
        val rec = state.recommendation
        SectionCard(
            title = "Voices & Models",
            icon = Icons.Rounded.RecordVoiceOver,
            subtitle = "Listen to attached voice samples before downloading",
        ) {
            // Selected family card with Preview button + Browse (7) toggle
            val curFam = state.selectedFamily
            val curSamplePlaying = state.playingSampleFamilyId == curFam.id
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = MaterialTheme.shapes.medium,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(curFam.displayName, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(curFam.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilledTonalButton(
                            onClick = { onToggleSamplePreview(curFam.id) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Icon(
                                if (curSamplePlaying) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (curSamplePlaying) "Stop Sample" else "Preview Voice (${curFam.sampleDurationSec.toInt().coerceAtLeast(1)}s)",
                                maxLines = 1,
                            )
                        }
                        OutlinedButton(
                            onClick = { showVoiceBrowser = !showVoiceBrowser },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text("All Voices (${TtsModelCatalog.FAMILIES.size})", maxLines = 1)
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                if (showVoiceBrowser) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }

            // Expandable 7-voice comparison list with inline sample player per voice
            AnimatedVisibility(visible = showVoiceBrowser) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    TtsModelCatalog.FAMILIES.forEach { fam ->
                        val isSel = fam.id == curFam.id
                        val anyInstalled = TtsModelCatalog.presetsForFamily(fam.id).any { st.isInstalled(it.id) }
                        val famPlaying = state.playingSampleFamilyId == fam.id
                        Surface(
                            color = if (isSel) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f) else MaterialTheme.colorScheme.surfaceContainerLowest,
                            shape = MaterialTheme.shapes.small,
                            border = BorderStroke(
                                1.dp,
                                if (isSel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onSelectFamily(fam.id)
                                    showVoiceBrowser = false
                                },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(
                                            fam.displayName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        if (anyInstalled) {
                                            Icon(Icons.Rounded.CheckCircle, "Installed", Modifier.size(15.dp), tint = sc.ready)
                                        }
                                    }
                                    Text(
                                        "${fam.sampleLabel} · ${fam.sampleDurationSec.toInt().coerceAtLeast(1)}s sample",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                FilledTonalIconButton(
                                    onClick = { onToggleSamplePreview(fam.id) },
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    Icon(
                                        if (famPlaying) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                                        contentDescription = if (famPlaying) "Stop sample" else "Play sample",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (rec != null) {
                // Symmetrical 1-row precision selector (never wraps onto orphan second row)
                val presets = state.activeFamilyPresets
                if (presets.size > 1) {
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        presets.forEachIndexed { idx, p ->
                            val isRec = p.id == rec.recommendedPresetId
                            val isInstalled = st.isInstalled(p.id)
                            SegmentedButton(
                                selected = selected.id == p.id,
                                onClick = { onSelectPrecision(p.precision) },
                                shape = SegmentedButtonDefaults.itemShape(index = idx, count = presets.size),
                            ) {
                                Text(
                                    text = buildString {
                                        append(p.precision.label)
                                        if (isRec) append(" ★")
                                        if (isInstalled) append(" ✓")
                                    },
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                } else {
                    presets.firstOrNull()?.let { p ->
                        Text(
                            text = "${p.precision.label} (${p.archiveBytes / 1_048_576} MB)" + if (st.isInstalled(p.id)) " ✓ Installed" else "",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                // Compact Recommendation + Compatibility Table
                Surface(
                    color = if (rec.allIncompatible) sc.errorContainer.copy(alpha = 0.65f) else MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = rec.recommendedPresetId?.let { recId ->
                                "Recommended: ${TtsModelCatalog.findById(recId)?.displayName ?: recId}"
                            } ?: "Insufficient RAM to recommend safely",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (rec.allIncompatible) sc.error else sc.ready,
                        )
                        Row(Modifier.fillMaxWidth()) {
                            Text("Config", Modifier.weight(0.75f), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                            Text("Est. RAM", Modifier.weight(0.9f), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                            Text("Avail RAM", Modifier.weight(0.85f), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                            Text("Status", Modifier.weight(0.95f), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        rec.configurations.forEach { row ->
                            val rowColor = when (row.status) {
                                CompatibilityStatus.COMPATIBLE -> sc.ready
                                CompatibilityStatus.TIGHT -> sc.warning
                                CompatibilityStatus.INCOMPATIBLE -> sc.error
                            }
                            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(row.preset.precision.label, Modifier.weight(0.75f), style = MaterialTheme.typography.bodySmall)
                                Text("${row.breakdown.totalRequiredRamMb} MB", Modifier.weight(0.9f), style = MaterialTheme.typography.bodySmall)
                                Text("${row.availableSystemRamMb} MB", Modifier.weight(0.85f), style = MaterialTheme.typography.bodySmall)
                                Text(row.status.label, Modifier.weight(0.95f), style = MaterialTheme.typography.bodySmall, color = rowColor, fontWeight = FontWeight.SemiBold)
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            TextButton(
                                onClick = { showMemoryBreakdown = !showMemoryBreakdown },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                modifier = Modifier.height(26.dp),
                            ) {
                                Text(if (showMemoryBreakdown) "Hide breakdown" else "Memory breakdown", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        AnimatedVisibility(visible = showMemoryBreakdown) {
                            val selCompat = rec.configurations.firstOrNull { it.preset.id == selected.id }
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(rec.recommendationReason, style = MaterialTheme.typography.bodySmall)
                                if (selCompat != null) {
                                    val b = selCompat.breakdown
                                    Text(
                                        "${selected.precision.label}: weights ${b.modelWeightsMb} + load ${b.loadingOverheadMb} + runtime ${b.runtimeBuffersMb} + cache ${b.stateOrCacheMb} + framework ${b.frameworkOverheadMb} + audio ${b.audioBuffersMb} + margin ${b.safetyMarginMb} MB",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }

                val selectedCompat = rec.configurations.firstOrNull { it.preset.id == selected.id }
                if (selectedCompat != null && selectedCompat.status != CompatibilityStatus.COMPATIBLE) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Override Memory Guard", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                            Text("Exceeds safe free RAM headroom.", style = MaterialTheme.typography.bodySmall, color = sc.warning)
                        }
                        Switch(checked = state.overrideMemoryGuard, onCheckedChange = onToggleMemoryOverride)
                    }
                }
            }

            // Primary Model Action Row
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (downloading) {
                    FilledTonalButtonCompat(
                        label = "Cancel Download",
                        icon = Icons.Rounded.Cancel,
                        onClick = onCancelDownload,
                        isError = true,
                        modifier = Modifier.weight(1f),
                    )
                } else if (!installedSelected) {
                    Button(
                        onClick = onDownload,
                        enabled = !busyModelOp,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Rounded.Download, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Download (${selected.archiveBytes / 1_048_576} MB)", maxLines = 1)
                    }
                } else {
                    val isLoaded = loaded?.id == selected.id
                    if (!isLoaded) {
                        Button(
                            onClick = onLoad,
                            enabled = !busyModelOp,
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Rounded.PlayArrow, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (busyModelOp) "Loading…" else "Load ${selected.precision.label}", maxLines = 1)
                        }
                    } else {
                        OutlinedButton(
                            onClick = onUnload,
                            enabled = !busyModelOp,
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Rounded.Stop, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Unload", maxLines = 1)
                        }
                    }
                    OutlinedButton(onClick = onDelete, enabled = !busyModelOp) {
                        Icon(Icons.Rounded.Delete, contentDescription = "Delete model", modifier = Modifier.size(18.dp))
                    }
                }
            }
        }

        // 3. Clean Speak Studio Card
        SectionCard(
            title = "Speak",
            icon = Icons.AutoMirrored.Rounded.VolumeUp,
            subtitle = loaded?.displayName ?: "Load a downloaded model above to synthesize custom text",
        ) {
            if (activePreset.languages.size > 1) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    activePreset.languages.forEach { lang ->
                        FilterChip(
                            selected = state.selectedLanguageCode.equals(lang.code, ignoreCase = true),
                            onClick = { onSelectLanguage(lang.code) },
                            label = { Text(lang.displayName) },
                        )
                    }
                }
            }

            val visibleVoices = remember(activePreset.id, state.selectedLanguageCode) {
                activePreset.voices
                    .filter { it.languageCode.equals(state.selectedLanguageCode, ignoreCase = true) }
                    .ifEmpty { activePreset.voices.take(12) }
            }
            if (visibleVoices.size > 1) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    visibleVoices.forEach { voice ->
                        FilterChip(
                            selected = state.selectedVoiceId == voice.id,
                            onClick = { onSelectVoice(voice.id) },
                            label = { Text(voice.name) },
                        )
                    }
                }
            }

            val recorderVisible = showVoiceRecorder ||
                activePreset.supportsVoiceCloning ||
                state.recordingVoice ||
                state.hasRecordedVoiceClip

            // Sample phrase shortcuts + Record Voice toggle on clean separate rows so nothing clips
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Sample phrases",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    onClick = { showVoiceRecorder = !recorderVisible },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Icon(Icons.Rounded.Mic, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (recorderVisible) "Hide Mic" else "Record Voice", maxLines = 1, softWrap = false)
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SuggestionChip(
                    onClick = { onUpdateInputText("नमस्ते, आज मौसम बहुत अच्छा है।") },
                    label = { Text("Short Hindi", maxLines = 1, softWrap = false) },
                )
                SuggestionChip(
                    onClick = { onUpdateInputText("यूनिवर्सल ऑफलाइन एआई अब आपके फोन पर बिना इंटरनेट के हिंदी और अंग्रेजी आवाज़ बना सकता है।") },
                    label = { Text("Long Hindi", maxLines = 1, softWrap = false) },
                )
                SuggestionChip(
                    onClick = { onUpdateInputText("Hello, local text to speech is ready.") },
                    label = { Text("Short EN", maxLines = 1, softWrap = false) },
                )
            }

            OutlinedTextField(
                value = state.inputText,
                onValueChange = onUpdateInputText,
                label = { Text("Text to speak") },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )

            AnimatedVisibility(visible = recorderVisible) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = MaterialTheme.shapes.medium,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    if (activePreset.supportsVoiceCloning) "Record Voice & Cloning (PocketTTS)" else "Direct Voice Recorder",
                                    style = MaterialTheme.typography.labelLarge,
                                )
                                Text(
                                    state.referenceAudioName ?: "Read the written text below aloud into your mic or pick a WAV",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(
                                onClick = onSyncRecordPromptWithSpeakText,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) { Text("Use Speak text") }
                        }

                        OutlinedTextField(
                            value = state.recordPromptText,
                            onValueChange = onUpdateRecordPromptText,
                            label = { Text("Written text to record") },
                            minLines = 2,
                            maxLines = 3,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        if (state.recordingVoice) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    "Recording ${"%.1f".format(state.recordingDurationMs / 1000.0)}s… speak clearly",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = sc.error,
                                )
                                LinearProgressIndicator(
                                    progress = { state.recordingLevel.coerceIn(0.05f, 1f) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (state.recordingVoice) {
                                FilledTonalButtonCompat(
                                    label = "Stop (${"%.1f".format(state.recordingDurationMs / 1000.0)}s)",
                                    icon = Icons.Rounded.Stop,
                                    onClick = onStopVoiceRecording,
                                    isError = true,
                                    modifier = Modifier.weight(1f),
                                )
                            } else {
                                FilledTonalButton(
                                    onClick = onStartVoiceRecording,
                                    enabled = !state.synthesizing && !state.benchmarking,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Rounded.Mic, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (state.hasRecordedVoiceClip) "Re-record" else "Record Mic", maxLines = 1)
                                }
                                OutlinedButton(onClick = onPickReferenceAudio, contentPadding = PaddingValues(horizontal = 12.dp)) {
                                    Text("Pick WAV", maxLines = 1)
                                }
                            }
                        }

                        if (state.hasReferenceAudio && !state.recordingVoice) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = onReplayRecordedVoice,
                                    enabled = !state.playingAudio,
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 10.dp),
                                ) {
                                    Icon(Icons.Rounded.PlayArrow, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Play Clip", maxLines = 1)
                                }
                                OutlinedButton(
                                    onClick = onSaveRecordedVoice,
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 10.dp),
                                ) {
                                    Icon(Icons.Rounded.Save, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Save WAV", maxLines = 1)
                                }
                                TextButton(onClick = onClearReferenceAudio) { Text("Clear") }
                            }
                            if (!activePreset.supportsVoiceCloning) {
                                TextButton(
                                    onClick = { onSelectFamily("pocket_tts") },
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                ) {
                                    Text("Switch to PocketTTS to clone & speak with this voice")
                                }
                            }
                        }
                    }
                }
            }

            // Collapsible Audio Options (Speed / Sample Rate / Format)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Speed ${"%.2f".format(state.speed)}x · ${state.sampleRateOption.label} · ${state.outputFormat.apiId.uppercase()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    onClick = { showAudioOptions = !showAudioOptions },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Icon(Icons.Rounded.Tune, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (showAudioOptions) "Done" else "Options")
                }
            }

            AnimatedVisibility(visible = showAudioOptions) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Slider(value = state.speed, onValueChange = onUpdateSpeed, valueRange = 0.5f..2.0f)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TtsSampleRateOption.entries.forEach { srOpt ->
                            FilterChip(
                                selected = state.sampleRateOption == srOpt,
                                onClick = { onUpdateSampleRate(srOpt) },
                                label = { Text(srOpt.label) },
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TtsAudioFormat.entries.forEach { fmt ->
                            FilterChip(
                                selected = state.outputFormat == fmt,
                                onClick = { onUpdateFormat(fmt) },
                                label = { Text(fmt.label) },
                            )
                        }
                    }
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.synthesizing || (state.playingAudio && state.playingSampleFamilyId == null)) {
                    FilledTonalButtonCompat(
                        label = "Stop / Cancel",
                        icon = Icons.Rounded.Stop,
                        onClick = onStopOrCancel,
                        isError = true,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Button(
                        onClick = onSpeakStream,
                        enabled = loaded != null && !state.benchmarking && !state.recordingVoice,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Rounded.GraphicEq, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Speak", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onExport,
                        enabled = loaded != null && !state.benchmarking && !state.recordingVoice,
                    ) {
                        Icon(Icons.Rounded.Save, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Save ${state.outputFormat.apiId.uppercase()}", maxLines = 1)
                    }
                }
            }

            if (state.hasGeneratedAudio) {
                OutlinedButton(
                    onClick = onReplay,
                    enabled = !state.synthesizing && !state.playingAudio && !state.recordingVoice,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Rounded.PlayArrow, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Replay (${state.lastAudioDurationMs} ms · ${state.lastEncodedSizeBytes / 1024} KB)", maxLines = 1)
                }
            }
        }

        // 4. Compact Benchmark & Telemetry Card
        SectionCard(
            title = "Benchmarks & Memory",
            icon = Icons.Rounded.Speed,
            subtitle = state.lastMetrics?.let { m ->
                "TTFA ${m.timeToFirstAudioMs} ms · RTF ${"%.2f".format(m.realTimeFactor)} · ${m.peakSystemRssMb} MB RSS"
            } ?: "Measure real TTFA, peak RSS/native heap, and unload cleanup",
            trailing = {
                if (state.lastMetrics != null || state.lastBenchmark != null) {
                    TextButton(onClick = { showBenchmarkDetails = !showBenchmarkDetails }) {
                        Text(if (showBenchmarkDetails) "Hide" else "Details")
                    }
                }
            },
        ) {
            AnimatedVisibility(visible = showBenchmarkDetails || state.lastBenchmark != null) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    state.lastMetrics?.let { m ->
                        InfoLine("Latest Synthesis", "${m.presetId} (${m.precision.label})")
                        InfoLine("TTFA / Total", "${m.timeToFirstAudioMs} ms / ${m.totalGenerationTimeMs} ms (${m.audioDurationMs} ms audio, RTF ${"%.2f".format(m.realTimeFactor)})")
                        InfoLine("Peak RSS / Native", "${m.peakSystemRssMb} MB RSS · ${m.nativeHeapAllocatedMb} MB native · ${m.peakGpuVramMb} MB VRAM")
                    }
                    state.lastBenchmark?.let { b ->
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        InfoLine("Short (${b.shortSample.textChars} ch)", "TTFA ${b.shortSample.metrics.timeToFirstAudioMs}ms · Total ${b.shortSample.metrics.totalGenerationTimeMs}ms · Valid=${b.shortSample.validation.valid}")
                        InfoLine("Long (${b.longSample.textChars} ch)", "TTFA ${b.longSample.metrics.timeToFirstAudioMs}ms · Total ${b.longSample.metrics.totalGenerationTimeMs}ms · Valid=${b.longSample.validation.valid}")
                        InfoLine("Unload Cleanup", "RSS ${b.rssBeforeUnloadMb} -> ${b.rssAfterUnloadMb} MB · Native ${b.nativeHeapBeforeUnloadMb} -> ${b.nativeHeapAfterUnloadMb} MB")
                    }
                }
            }

            OutlinedButton(
                onClick = onRunBenchmarks,
                enabled = installedSelected && !state.benchmarking && !state.synthesizing && !downloading,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Rounded.Speed, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (state.benchmarking) "Running Benchmark…" else "Run Latency & Memory Benchmark")
            }
        }
    }
}

@Composable
private fun FilledTonalButtonCompat(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
    isError: Boolean,
    modifier: Modifier = Modifier,
) {
    val sc = ProviderThemeDefaults.statusColors
    FilledTonalButton(
        onClick = onClick,
        modifier = modifier.height(44.dp),
        colors = if (isError) {
            ButtonDefaults.filledTonalButtonColors(containerColor = sc.errorContainer, contentColor = sc.error)
        } else {
            ButtonDefaults.filledTonalButtonColors()
        },
    ) {
        Icon(icon, null, Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, maxLines = 1)
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.38f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(0.62f),
        )
    }
}

private fun formatGb(mb: Long): String = "%.2f GB".format(mb / 1024.0)

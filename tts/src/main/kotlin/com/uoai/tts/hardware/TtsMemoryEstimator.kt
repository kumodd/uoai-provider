package com.uoai.tts.hardware

import com.uoai.tts.TtsBackendKind
import com.uoai.tts.TtsFamily
import com.uoai.tts.TtsModelCatalog
import com.uoai.tts.TtsModelPreset
import com.uoai.tts.TtsPrecision
import kotlinx.serialization.Serializable
import java.io.File

@Serializable
enum class CompatibilityStatus(val label: String) {
    COMPATIBLE("Compatible"),
    TIGHT("Tight"),
    INCOMPATIBLE("Incompatible"),
}

@Serializable
data class MemoryEstimateConfig(
    val safetyMarginFraction: Float = 0.25f,
    val minimumOsReserveMb: Long = 256L,
    val concurrentHeavyModelReserveMb: Long = 0L,
)

@Serializable
data class TtsMemoryBreakdown(
    val modelWeightsMb: Long,
    val loadingOverheadMb: Long,
    val runtimeBuffersMb: Long,
    val stateOrCacheMb: Long,
    val audioBuffersMb: Long,
    val frameworkOverheadMb: Long,
    val safetyMarginMb: Long,
    val totalRequiredRamMb: Long,
    val requiredDedicatedVramMb: Long = 0L,
    val measuredFromDisk: Boolean = false,
)

@Serializable
data class TtsConfigurationCompatibility(
    val preset: TtsModelPreset,
    val breakdown: TtsMemoryBreakdown,
    val availableSystemRamMb: Long,
    val availableDedicatedVramMb: Long?,
    val status: CompatibilityStatus,
    val reason: String,
)

@Serializable
data class TtsRecommendationReport(
    val hardware: TtsHardwareSnapshot,
    val family: TtsFamily,
    val configurations: List<TtsConfigurationCompatibility>,
    val recommendedPresetId: String?,
    val recommendationReason: String,
    val executionNote: String,
    val allIncompatible: Boolean,
)

object TtsMemoryEstimator {
    fun estimate(
        preset: TtsModelPreset,
        installedModelDir: File? = null,
        config: MemoryEstimateConfig = MemoryEstimateConfig(),
    ): TtsMemoryBreakdown {
        val measuredWeightMb = measureActualWeightMb(installedModelDir)
        val weightsMb = measuredWeightMb ?: preset.estimatedWeightRamMb

        // ONNX Runtime graph initialization + execution session overhead depends on backend complexity.
        val loadingOverheadMb = when (preset.backend) {
            TtsBackendKind.VITS -> 36L
            TtsBackendKind.KOKORO -> 72L
            TtsBackendKind.POCKET_TTS -> 84L
        }
        // Working activations, FFT / iSTFT, and tensor arenas scale with weight precision & hidden width.
        val runtimeBuffersMb = when (preset.backend) {
            TtsBackendKind.VITS -> (weightsMb * 0.45f).toLong().coerceAtLeast(24L)
            TtsBackendKind.KOKORO -> (weightsMb * 0.55f).toLong().coerceAtLeast(80L)
            TtsBackendKind.POCKET_TTS -> (weightsMb * 0.50f).toLong().coerceAtLeast(64L)
        }
        // Flow / KV state or acoustic decoder state.
        val stateOrCacheMb = when (preset.backend) {
            TtsBackendKind.VITS -> 16L
            TtsBackendKind.KOKORO -> 48L
            TtsBackendKind.POCKET_TTS -> 64L
        }
        // 24 kHz / 22.05 kHz float32 + int16 streaming chunk + WAV output buffers.
        val audioBuffersMb = 24L
        // JNI + espeak-ng / piper-phonemize dictionaries when phonemizer is needed.
        val frameworkOverheadMb = if (preset.requiresPhonemizer) 32L else 12L

        val baseWorkingMb = weightsMb + loadingOverheadMb + runtimeBuffersMb + stateOrCacheMb + audioBuffersMb + frameworkOverheadMb
        val safetyMarginMb = (baseWorkingMb * config.safetyMarginFraction.coerceAtLeast(0.10f)).toLong()
            .coerceAtLeast(32L)
        val totalRequiredMb = baseWorkingMb + safetyMarginMb

        return TtsMemoryBreakdown(
            modelWeightsMb = weightsMb,
            loadingOverheadMb = loadingOverheadMb,
            runtimeBuffersMb = runtimeBuffersMb,
            stateOrCacheMb = stateOrCacheMb,
            audioBuffersMb = audioBuffersMb,
            frameworkOverheadMb = frameworkOverheadMb,
            safetyMarginMb = safetyMarginMb,
            totalRequiredRamMb = totalRequiredMb,
            requiredDedicatedVramMb = 0L,
            measuredFromDisk = measuredWeightMb != null,
        )
    }

    private fun measureActualWeightMb(dir: File?): Long? {
        if (dir == null || !dir.isDirectory) return null
        val bytes = dir.walkTopDown()
            .filter { it.isFile && (it.name.endsWith(".onnx") || it.name.endsWith(".bin") || it.name.endsWith(".onnx.data")) }
            .sumOf { it.length() }
        if (bytes <= 0L) return null
        return ((bytes + 1_048_575L) / 1_048_576L).coerceAtLeast(1L)
    }
}

object TtsModelRecommender {
    fun evaluateFamily(
        family: TtsFamily,
        hardware: TtsHardwareSnapshot,
        installedDirsByPresetId: Map<String, File> = emptyMap(),
        estimateConfig: MemoryEstimateConfig = MemoryEstimateConfig(),
    ): TtsRecommendationReport {
        val presets = TtsModelCatalog.presetsForFamily(family.id)
        val effectiveAvailRamMb = (hardware.availableSystemRamMb - estimateConfig.concurrentHeavyModelReserveMb)
            .coerceAtLeast(0L)

        val rows = presets.map { preset ->
            val breakdown = TtsMemoryEstimator.estimate(
                preset = preset,
                installedModelDir = installedDirsByPresetId[preset.id],
                config = estimateConfig,
            )
            // Always evaluate against CURRENTLY available RAM (never total RAM alone).
            val minSafeRamWithOsReserve = breakdown.totalRequiredRamMb + estimateConfig.minimumOsReserveMb
            val status = when {
                hardware.lowMemoryFlag && effectiveAvailRamMb < minSafeRamWithOsReserve ->
                    CompatibilityStatus.INCOMPATIBLE
                effectiveAvailRamMb < breakdown.totalRequiredRamMb ->
                    CompatibilityStatus.INCOMPATIBLE
                effectiveAvailRamMb < minSafeRamWithOsReserve ->
                    CompatibilityStatus.TIGHT
                else ->
                    CompatibilityStatus.COMPATIBLE
            }
            val reason = when (status) {
                CompatibilityStatus.INCOMPATIBLE ->
                    "Needs ~${breakdown.totalRequiredRamMb} MB runtime RAM (+${estimateConfig.minimumOsReserveMb} MB OS reserve recommended); only $effectiveAvailRamMb MB currently free."
                CompatibilityStatus.TIGHT ->
                    "Fits within $effectiveAvailRamMb MB available RAM, though below the recommended +${estimateConfig.minimumOsReserveMb} MB OS headroom buffer."
                CompatibilityStatus.COMPATIBLE ->
                    "Fits safely within $effectiveAvailRamMb MB currently available RAM (~${breakdown.totalRequiredRamMb} MB estimated peak)."
            }
            TtsConfigurationCompatibility(
                preset = preset,
                breakdown = breakdown,
                availableSystemRamMb = effectiveAvailRamMb,
                availableDedicatedVramMb = hardware.dedicatedVramAvailableMb,
                status = status,
                reason = reason,
            )
        }

        val compatibleRows = rows.filter { it.status == CompatibilityStatus.COMPATIBLE }
        val tightRows = rows.filter { it.status == CompatibilityStatus.TIGHT }

        val recommendedRow: TtsConfigurationCompatibility? = selectBestRow(
            compatibleRows = compatibleRows,
            tightRows = tightRows,
            hardware = hardware,
            availableRamMb = effectiveAvailRamMb,
            estimateConfig = estimateConfig,
        )

        val reason = when {
            recommendedRow == null ->
                "Neither configuration fits safely inside $effectiveAvailRamMb MB currently available RAM. Unload other models or free memory before loading."
            recommendedRow.preset.precision == TtsPrecision.FP32 ->
                "${recommendedRow.preset.displayName} recommended: $effectiveAvailRamMb MB currently free provides ample headroom for full FP32 precision (~${recommendedRow.breakdown.totalRequiredRamMb} MB)."
            recommendedRow.preset.precision == TtsPrecision.FP16 ->
                "${recommendedRow.preset.displayName} recommended: balances precision against $effectiveAvailRamMb MB currently free RAM."
            else -> buildString {
                append("${recommendedRow.preset.displayName} recommended: ")
                val fp32Row = rows.firstOrNull { it.preset.precision == TtsPrecision.FP32 }
                if (fp32Row != null && fp32Row.status != CompatibilityStatus.COMPATIBLE) {
                    append("FP32 (~${fp32Row.breakdown.totalRequiredRamMb} MB) lacks safe headroom in $effectiveAvailRamMb MB available RAM")
                } else {
                    append("saves ~${((fp32Row?.breakdown?.totalRequiredRamMb ?: recommendedRow.breakdown.totalRequiredRamMb) - recommendedRow.breakdown.totalRequiredRamMb).coerceAtLeast(0L)} MB RAM and storage with low latency")
                }
                if (hardware.supportsArmInt8DotProd) {
                    append(" while using ARMv8.2-A INT8 SDOT CPU acceleration")
                }
                append(".")
            }
        }

        val execNote = if (hardware.cudaAvailable && hardware.dedicatedVramAvailableMb != null) {
            "Dedicated GPU VRAM available: ${hardware.dedicatedVramAvailableMb} MB."
        } else {
            "Android SoC has no dedicated CUDA VRAM (${hardware.gpuName}); sherpa-onnx ONNX Runtime runs on CPU using unified system RAM (${hardware.availableSystemRamMb} MB available)."
        }

        return TtsRecommendationReport(
            hardware = hardware,
            family = family,
            configurations = rows,
            recommendedPresetId = recommendedRow?.preset?.id,
            recommendationReason = reason,
            executionNote = execNote,
            allIncompatible = recommendedRow == null,
        )
    }

    private fun selectBestRow(
        compatibleRows: List<TtsConfigurationCompatibility>,
        tightRows: List<TtsConfigurationCompatibility>,
        hardware: TtsHardwareSnapshot,
        availableRamMb: Long,
        estimateConfig: MemoryEstimateConfig,
    ): TtsConfigurationCompatibility? {
        if (compatibleRows.isEmpty()) {
            // If only Tight INT8/FP16 fits, recommend only non-heavy INT8 when strictly above bare model cost, else none safe.
            return tightRows.firstOrNull { it.preset.precision == TtsPrecision.INT8 }
                ?: tightRows.firstOrNull()
        }
        val fp32 = compatibleRows.firstOrNull { it.preset.precision == TtsPrecision.FP32 }
        val int8 = compatibleRows.firstOrNull { it.preset.precision == TtsPrecision.INT8 }
        val fp16 = compatibleRows.firstOrNull { it.preset.precision == TtsPrecision.FP16 }

        // Recommend FP32 only when available RAM provides generous headroom (>768 MB above requirement + OS reserve)
        // and no concurrent heavy LLM/ASR model pressure is active; otherwise prefer INT8 on mobile ARM64.
        if (fp32 != null && !hardware.lowMemoryFlag && estimateConfig.concurrentHeavyModelReserveMb == 0L) {
            val comfortableHeadroomMb = fp32.breakdown.totalRequiredRamMb + estimateConfig.minimumOsReserveMb + 768L
            if (availableRamMb >= comfortableHeadroomMb && (int8 == null || fp32.breakdown.totalRequiredRamMb <= 250L)) {
                return fp32
            }
        }
        return int8 ?: fp16 ?: fp32
    }
}

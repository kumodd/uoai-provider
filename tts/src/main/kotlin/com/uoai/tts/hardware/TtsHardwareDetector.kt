package com.uoai.tts.hardware

import android.os.Build
import android.os.Debug
import com.uoai.core.resources.DeviceResourceMonitor
import kotlinx.serialization.Serializable
import java.io.File

@Serializable
data class TtsHardwareSnapshot(
    val totalSystemRamMb: Long,
    val availableSystemRamMb: Long,
    val usedSystemRamMb: Long,
    val lowMemoryFlag: Boolean,
    val processRssMb: Long,
    val processPeakRssMb: Long,
    val nativeHeapAllocatedMb: Long,
    val gpuAvailable: Boolean,
    val gpuName: String,
    val gpuVendor: String,
    val dedicatedVramTotalMb: Long? = null,
    val dedicatedVramAvailableMb: Long? = null,
    val gpuComputeCapability: String,
    val osDescription: String,
    val cpuArchitecture: String,
    val cpuPerformanceCores: Int,
    val supportsArmInt8DotProd: Boolean,
    val supportsArmFp16: Boolean,
    val activeExecutionBackend: String,
    val cudaAvailable: Boolean = false,
)

interface TtsHardwareDetector {
    fun inspect(): TtsHardwareSnapshot
}

/**
 * Inspects live Android RAM (`ActivityManager.MemoryInfo`), native process RSS/HWM (`/proc/self`),
 * CPU ISA extensions (`asimddp`, `asimdhp`), and mobile GPU properties without assuming CUDA or discrete VRAM.
 */
class AndroidTtsHardwareDetector(
    private val resourceMonitor: DeviceResourceMonitor,
) : TtsHardwareDetector {
    override fun inspect(): TtsHardwareSnapshot {
        val mem = resourceMonitor.memoryInfo()
        val used = (mem.totalMb - mem.availMb).coerceAtLeast(0L)
        val cpuInfo = runCatching { File("/proc/cpuinfo").readText() }.getOrDefault("")
        val cpuFeatures = cpuInfo.lineSequence()
            .firstOrNull { it.startsWith("Features") }
            ?.substringAfter(':', "")
            ?.trim()
            .orEmpty()
        val supportsDotProd = cpuFeatures.contains("asimddp")
        val supportsFp16 = cpuFeatures.contains("asimdhp")
        val hwName = readProp("ro.hardware").ifBlank { Build.HARDWARE ?: "arm64" }
        val eglProp = readProp("ro.hardware.egl").ifBlank { readProp("ro.board.platform") }
        val hasOpenCl = File("/vendor/lib64/libOpenCL.so").exists() || File("/system/vendor/lib64/libOpenCL.so").exists()
        val vulkanLibs = File("/vendor/lib64/hw").listFiles()
            ?.filter { it.name.startsWith("vulkan.") && it.name.endsWith(".so") }
            ?.map { it.name.removePrefix("vulkan.").removeSuffix(".so") }
            .orEmpty()
        val gpuAvailable = hasOpenCl || vulkanLibs.isNotEmpty() || eglProp.isNotBlank()
        val gpuVendorLabel = when {
            vulkanLibs.any { it.contains("mali", ignoreCase = true) } -> "ARM Mali / MediaTek"
            vulkanLibs.any { it.contains("adreno", ignoreCase = true) } -> "Qualcomm Adreno"
            eglProp.isNotBlank() -> eglProp
            else -> "SoC Integrated"
        }
        val gpuNameLabel = if (gpuAvailable) {
            "Unified SoC GPU ($hwName" + (if (vulkanLibs.isNotEmpty()) ", Vulkan: ${vulkanLibs.joinToString("/")}" else "") + ")"
        } else {
            "Unavailable"
        }
        val capabilityParts = buildList {
            if (hasOpenCl) add("OpenCL")
            if (vulkanLibs.isNotEmpty()) add("Vulkan")
            add("NNAPI (API ${Build.VERSION.SDK_INT})")
            add("CUDA unavailable (Android)")
        }
        val abis = Build.SUPPORTED_ABIS?.joinToString(", ").orEmpty().ifBlank { System.getProperty("os.arch") ?: "arm64-v8a" }
        val isaSuffix = buildList {
            if (supportsFp16) add("FP16")
            if (supportsDotProd) add("INT8 SDOT")
        }.joinToString(", ")
        val cpuArch = if (isaSuffix.isNotEmpty()) "$abis ($isaSuffix)" else abis

        val (rssMb, peakRssMb) = readProcessRssAndPeakMb()
        val nativeHeapMb = runCatching { Debug.getNativeHeapAllocatedSize() / BYTES_PER_MB }.getOrDefault(0L)

        return TtsHardwareSnapshot(
            totalSystemRamMb = mem.totalMb,
            availableSystemRamMb = mem.availMb,
            usedSystemRamMb = used,
            lowMemoryFlag = mem.lowMemory,
            processRssMb = rssMb,
            processPeakRssMb = peakRssMb,
            nativeHeapAllocatedMb = nativeHeapMb,
            gpuAvailable = gpuAvailable,
            gpuName = gpuNameLabel,
            gpuVendor = gpuVendorLabel,
            dedicatedVramTotalMb = null,
            dedicatedVramAvailableMb = null,
            gpuComputeCapability = capabilityParts.joinToString(" · "),
            osDescription = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            cpuArchitecture = cpuArch,
            cpuPerformanceCores = resourceMonitor.availableCpuCores(),
            supportsArmInt8DotProd = supportsDotProd,
            supportsArmFp16 = supportsFp16,
            activeExecutionBackend = "CPU (ONNX Runtime ARM64)",
            cudaAvailable = false,
        )
    }

    private fun readProp(key: String): String = runCatching {
        val sp = Class.forName("android.os.SystemProperties")
        val get = sp.getMethod("get", String::class.java, String::class.java)
        (get.invoke(null, key, "") as? String).orEmpty().trim()
    }.getOrDefault("")

    companion object {
        private const val BYTES_PER_MB = 1_048_576L

        /** Reads live Linux `/proc/self/status` `VmRSS` and `VmHWM` in MiB (falls back to JVM heap if unavailable). */
        fun readProcessRssAndPeakMb(): Pair<Long, Long> {
            val statusFile = File("/proc/self/status")
            if (statusFile.canRead()) {
                var rssKb = 0L
                var hwmKb = 0L
                runCatching {
                    statusFile.forEachLine { line ->
                        when {
                            line.startsWith("VmRSS:") -> rssKb = parseKb(line)
                            line.startsWith("VmHWM:") -> hwmKb = parseKb(line)
                        }
                    }
                }
                if (rssKb > 0L) {
                    return (rssKb / 1024L) to (maxOf(hwmKb, rssKb) / 1024L)
                }
            }
            val rt = Runtime.getRuntime()
            val jvmUsed = ((rt.totalMemory() - rt.freeMemory()) / BYTES_PER_MB).coerceAtLeast(1L)
            return jvmUsed to jvmUsed
        }

        private fun parseKb(line: String): Long =
            line.substringAfter(':').trim().substringBefore(' ').toLongOrNull() ?: 0L
    }
}

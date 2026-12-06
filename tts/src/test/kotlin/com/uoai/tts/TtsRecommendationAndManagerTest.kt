package com.uoai.tts

import com.uoai.core.download.ResumableFileDownloader
import com.uoai.tts.audio.TtsAudioFormat
import com.uoai.tts.audio.TtsAudioUtils
import com.uoai.tts.hardware.CompatibilityStatus
import com.uoai.tts.hardware.TtsHardwareDetector
import com.uoai.tts.hardware.TtsHardwareSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.ServerSocket
import java.security.MessageDigest
import kotlin.concurrent.thread

class TtsRecommendationAndManagerTest {
    @get:Rule val tmp = TemporaryFolder()

    private class FakeHardwareDetector(var snapshot: TtsHardwareSnapshot) : TtsHardwareDetector {
        override fun inspect(): TtsHardwareSnapshot = snapshot
    }

    private fun hardware(
        totalMb: Long,
        availMb: Long,
        lowMemory: Boolean = false,
        int8DotProd: Boolean = true,
    ) = TtsHardwareSnapshot(
        totalSystemRamMb = totalMb,
        availableSystemRamMb = availMb,
        usedSystemRamMb = totalMb - availMb,
        lowMemoryFlag = lowMemory,
        processRssMb = 120L,
        processPeakRssMb = 140L,
        nativeHeapAllocatedMb = 24L,
        gpuAvailable = true,
        gpuName = "Unified SoC GPU (mt6893, Vulkan: mali)",
        gpuVendor = "ARM Mali / MediaTek",
        dedicatedVramTotalMb = null,
        dedicatedVramAvailableMb = null,
        gpuComputeCapability = "OpenCL · Vulkan · NNAPI · CUDA unavailable (Android)",
        osDescription = "Android 13 (API 33)",
        cpuArchitecture = "arm64-v8a (FP16, INT8 SDOT)",
        cpuPerformanceCores = 4,
        supportsArmInt8DotProd = int8DotProd,
        supportsArmFp16 = true,
        activeExecutionBackend = "CPU (ONNX Runtime ARM64)",
        cudaAvailable = false,
    )

    @Test fun recommenderUsesAvailableRamNotTotalRamAndHandlesInsufficientMemory() = runBlocking {
        // Device has 8 GB total RAM, but only 150 MB currently free -> must NOT recommend loading Kokoro!
        val detector = FakeHardwareDetector(hardware(totalMb = 8192L, availMb = 150L))
        val mgrScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dir = tmp.newFolder()
        val kokoroDir = File(dir, "kokoro-multilang-v1_0-int8").apply { mkdirs() }
        File(kokoroDir, "model.onnx").writeBytes(ByteArray(1024))
        File(kokoroDir, "voices.bin").writeBytes(ByteArray(128))
        File(kokoroDir, "tokens.txt").writeText("a 1\n")

        val provider = MockTtsProvider()
        val mgr = TtsModelManager(dir, provider, detector, mgrScope, verifySha256OnDownload = false)

        val tightReport = mgr.evaluateFamily("kokoro_v1_0")
        assertTrue(tightReport.allIncompatible)
        assertNull(tightReport.recommendedPresetId)
        assertTrue(tightReport.configurations.all { it.status == CompatibilityStatus.INCOMPATIBLE })

        // Attempting to load incompatible model without override fails safely
        val err = runCatching { mgr.load("kokoro-multilang-v1_0-int8", overrideMemoryGuard = false) }.exceptionOrNull()
        assertTrue(err is TtsInsufficientMemoryException)
        assertFalse(provider.isLoaded)

        // Manual override allows loading
        mgr.load("kokoro-multilang-v1_0-int8", overrideMemoryGuard = true)
        assertTrue(provider.isLoaded)
        mgr.unload()
        assertFalse(provider.isLoaded)

        // With ~900 MB free, INT8 Piper fits comfortably while Kokoro FP32 fails / stays tight -> recommends INT8
        detector.snapshot = hardware(totalMb = 7448L, availMb = 900L)
        val moderateReport = mgr.evaluateFamily("kokoro_v1_0")
        assertEquals("kokoro-multilang-v1_0-int8", moderateReport.recommendedPresetId)
        assertEquals(CompatibilityStatus.INCOMPATIBLE, moderateReport.configurations.first { it.preset.id == "kokoro-multilang-v1_0-fp32" }.status)

        // With 3200 MB free on smaller Piper model, FP32 is compatible & can be recommended cleanly
        detector.snapshot = hardware(totalMb = 8192L, availMb = 3200L)
        val highRamPiper = mgr.evaluateFamily("piper_hi_pratham")
        assertEquals("piper-hi-pratham-fp32", highRamPiper.recommendedPresetId)

        mgrScope.cancel()
    }

    @Test fun benchmarkStreamingCancellationAndAudioValidation() = runBlocking {
        val detector = FakeHardwareDetector(hardware(totalMb = 7448L, availMb = 2000L))
        val mgrScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dir = tmp.newFolder()
        val preset = TtsModelCatalog.findById("piper-hi-pratham-int8")!!
        val modelDir = File(dir, preset.id).apply { mkdirs() }
        File(modelDir, "hi_IN-pratham-medium.onnx").writeBytes(ByteArray(1024))
        File(modelDir, "tokens.txt").writeText("a 1\n")

        val provider = MockTtsProvider(chunkDelayMs = 15L)
        val mgr = TtsModelManager(dir, provider, detector, mgrScope, verifySha256OnDownload = false)
        val engine = DefaultTtsEngine(mgr, provider, mgrScope)

        mgr.load(preset.id)
        assertEquals(TtsModelLifecycleState.READY, mgr.status.value.state)

        // Short synthesis + resampling + WAV validation
        val res = engine.synthesize(
            TtsSynthesisRequest(
                requestId = "r1",
                text = "नमस्ते भारत",
                presetId = preset.id,
                languageCode = "hi",
                outputSampleRateHz = 24_000,
                outputFormat = TtsAudioFormat.WAV,
            ),
        )
        assertEquals(24_000, res.sampleRateHz)
        assertTrue(res.encodedBytes.size > 44)
        val (decodedSamples, decodedSr) = TtsAudioUtils.decodeWavBytes(res.encodedBytes)
        assertEquals(24_000, decodedSr)
        val validation = TtsAudioUtils.validateAudio(decodedSamples, decodedSr)
        assertTrue(validation.valid)
        assertTrue(res.metrics.timeToFirstAudioMs >= 1L)

        // Unsupported voice cloning on Piper throws cleanly
        val cloneErr = runCatching {
            engine.synthesize(
                TtsSynthesisRequest(
                    requestId = "r-clone",
                    text = "Hello",
                    referenceAudio = FloatArray(1000) { 0.1f },
                    referenceSampleRate = 16_000,
                ),
            )
        }.exceptionOrNull()
        assertTrue(cloneErr is TtsUnsupportedFeatureException)

        // Mid-stream cancellation stops generation cleanly
        val receivedChunks = mutableListOf<Int>()
        val streamJob = async {
            engine.synthesizeStream(
                TtsSynthesisRequest(requestId = "r-cancel", text = "A".repeat(120), languageCode = "hi"),
            ).collect { evt ->
                if (evt is TtsStreamEvent.AudioChunk) {
                    receivedChunks += evt.samples.size
                    engine.cancel("r-cancel")
                }
            }
        }
        withTimeout(2_000) { streamJob.await() }
        assertTrue(receivedChunks.isNotEmpty())

        // Benchmark short & long + unload memory tracking
        val bench = engine.runBenchmarkSuite(
            presetId = preset.id,
            shortText = "नमस्ते।",
            longText = "यह एक लंबा परीक्षण वाक्य है जो समय और मेमोरी को मापता है।",
            languageCode = "hi",
        )
        assertTrue(bench.shortSample.validation.valid)
        assertTrue(bench.longSample.validation.valid)
        assertFalse(provider.isLoaded)

        mgrScope.cancel()
    }

    @Test fun catalogChecksumsAndPresetsCoverBothInt8AndFp32Pairs() {
        TtsModelCatalog.FAMILIES.forEach { family ->
            val presets = TtsModelCatalog.presetsForFamily(family.id)
            assertTrue("Missing INT8 in ${family.id}", presets.any { it.precision == TtsPrecision.INT8 })
            assertTrue("Missing FP32 in ${family.id}", presets.any { it.precision == TtsPrecision.FP32 })
            assertTrue("Missing sampleAssetPath in ${family.id}", family.sampleAssetPath.isNotBlank())
            assertTrue("Missing sampleSourceUrl in ${family.id}", family.sampleSourceUrl.startsWith("https://"))
            assertTrue("Invalid sampleDurationSec in ${family.id}", family.sampleDurationSec > 0f)
            val assetsRoot = listOf(File("src/main/assets"), File("tts/src/main/assets")).firstOrNull { it.isDirectory }
            assertNotNull("Expected tts assets folder to exist", assetsRoot)
            val sampleFile = File(assetsRoot, family.sampleAssetPath)
            assertTrue("Missing bundled sample file ${sampleFile.path}", sampleFile.isFile && sampleFile.length() > 10_000L)
        }
        TtsModelCatalog.PRESETS.forEach { preset ->
            assertEquals(64, preset.sha256.length)
            assertTrue(preset.downloadUrl.startsWith("https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/"))
            assertTrue(preset.languages.isNotEmpty())
            assertTrue(preset.voices.isNotEmpty())
        }
    }

    @Test fun resumableDownloaderCancelsImmediatelyOnBlockedSocketAndCleansPartFile() = runBlocking {
        val dir = tmp.newFolder()
        val server = ServerSocket(0)
        val port = server.localPort
        thread(isDaemon = true) {
            runCatching {
                val sock = server.accept()
                sock.soTimeout = 1000
                runCatching { sock.getInputStream().read(ByteArray(1024)) }
                val out = sock.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 10000000\r\n\r\n".toByteArray())
                out.write(ByteArray(64 * 1024) { 0x42 })
                out.flush()
                Thread.sleep(10_000)
                sock.close()
            }
        }
        try {
            val downloader = ResumableFileDownloader()
            val target = File(dir, "model.tar.bz2")
            val part = File(dir, "model.tar.bz2.part")
            val job = async(Dispatchers.IO) {
                downloader.download("http://127.0.0.1:$port/model.tar.bz2", target)
            }
            withTimeout(3_000) {
                while (!part.exists() || part.length() == 0L) delay(20)
            }
            val t0 = System.currentTimeMillis()
            job.cancel(CancellationException("User cancelled"))
            val res = withTimeout(2_000) { runCatching { job.await() } }
            val elapsed = System.currentTimeMillis() - t0
            assertTrue("Expected rapid abort, took ${elapsed}ms", elapsed < 2_000)
            assertTrue(res.exceptionOrNull() is CancellationException)
        } finally {
            runCatching { server.close() }
        }
    }

    @Test fun primaryFailureFallsBackToVerifiedMultiFileMirrorAndRejectsCorruptHash() = runBlocking {
        val dir = tmp.newFolder()
        val detector = FakeHardwareDetector(hardware(totalMb = 8192L, availMb = 3200L))
        val mgrScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val provider = MockTtsProvider()
        val mgr = TtsModelManager(dir, provider, detector, mgrScope, verifySha256OnDownload = true)

        val onnxBytes = ByteArray(4096) { (it % 97).toByte() }
        val tokensBytes = "a 0\nb 1\n".toByteArray()
        fun shaHex(b: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

        val server = ServerSocket(0)
        val port = server.localPort
        val serveThread = thread(isDaemon = true) {
            repeat(6) {
                runCatching {
                    val sock = server.accept()
                    val req = sock.getInputStream().bufferedReader().readLine() ?: ""
                    val out = sock.getOutputStream()
                    val body = when {
                        req.contains("/archive.tar.bz2") -> {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
                            null
                        }
                        req.contains("/model.onnx") -> onnxBytes
                        req.contains("/tokens.txt") -> tokensBytes
                        else -> null
                    }
                    if (body != null) {
                        out.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray())
                        out.write(body)
                    }
                    out.flush()
                    sock.close()
                }
            }
        }

        try {
            val basePreset = TtsModelCatalog.findById("piper-hi-pratham-fp32")!!
            val validFallbackPreset = basePreset.copy(
                downloadUrl = "http://127.0.0.1:$port/archive.tar.bz2",
                hfFallbackFiles = listOf(
                    TtsFallbackFile("hi_IN-pratham-medium.onnx", "http://127.0.0.1:$port/model.onnx", onnxBytes.size.toLong(), shaHex(onnxBytes)),
                    TtsFallbackFile("tokens.txt", "http://127.0.0.1:$port/tokens.txt", tokensBytes.size.toLong(), shaHex(tokensBytes)),
                ),
            )
            mgr.downloadPresetWithFallback(validFallbackPreset)
            assertEquals(TtsModelLifecycleState.INSTALLED, mgr.status.value.state)
            assertNotNull(mgr.installedDirFor(validFallbackPreset.id))

            // Now corrupt checksum must fail cleanly and leave no partial installed folder
            mgr.deleteModel(validFallbackPreset.id)
            val corruptPreset = validFallbackPreset.copy(
                hfFallbackFiles = listOf(
                    TtsFallbackFile("hi_IN-pratham-medium.onnx", "http://127.0.0.1:$port/model.onnx", onnxBytes.size.toLong(), "0".repeat(64)),
                    TtsFallbackFile("tokens.txt", "http://127.0.0.1:$port/tokens.txt", tokensBytes.size.toLong(), shaHex(tokensBytes)),
                ),
            )
            mgr.downloadPresetWithFallback(corruptPreset)
            assertEquals(TtsModelLifecycleState.ERROR, mgr.status.value.state)
            assertNull(mgr.installedDirFor(corruptPreset.id))
            assertTrue(mgr.status.value.errorMessage?.contains("Checksum", ignoreCase = true) == true)
        } finally {
            runCatching { server.close() }
            serveThread.interrupt()
            mgrScope.cancel()
        }
    }
}

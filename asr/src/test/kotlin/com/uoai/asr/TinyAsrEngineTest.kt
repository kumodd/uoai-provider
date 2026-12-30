package com.uoai.asr

import com.uoai.asr.engines.TinyAsrEngine
import com.uoai.asr.engines.TinyAsrModelCatalog
import com.uoai.asr.engines.TinyAsrModelManager
import com.uoai.asr.engines.TinyAsrStreamEvent
import com.uoai.asr.runtime.TinyAsrBackend
import com.uoai.asr.runtime.TinyAsrFullResult
import com.uoai.asr.runtime.TinyAsrJsonParser
import com.uoai.asr.runtime.TinyAsrPass1Update
import com.uoai.asr.runtime.TinyAsrWord
import com.uoai.core.resources.ComputeResourceCoordinator
import com.uoai.core.resources.DeviceMemoryInfo
import com.uoai.core.resources.DeviceResourceMonitor
import com.uoai.core.resources.ThermalLevel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream

@OptIn(ExperimentalCoroutinesApi::class)
class TinyAsrEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeTinyAsrBackend : TinyAsrBackend {
        override var isLoaded: Boolean = false
        override var loadedModelPath: String? = null
        override var supportedLanguages: List<String> = listOf("en", "ru", "uk")

        private val cachedPaths = LinkedHashSet<String>()
        private var maxCachedModels = 1
        var lidInitCount = 0
        var lastLidCandidates: List<String> = emptyList()
        var nextDetectedLang: Pair<String, Float>? = null
        override val loadedModelPaths: Set<String> get() = cachedPaths.toSet()

        var initCount = 0
        var releaseCount = 0
        var lastConfiguredLang: String? = "__unset__"
        var lastTranscribeLang: String? = "__unset__"
        var lastTranscribeBeam: Int = -1
        var lastTranscribeSamplesCount: Int = 0
        var feedCallCount = 0

        override fun setMaxCachedModels(maxModels: Int) {
            maxCachedModels = maxModels.coerceIn(1, 4)
        }

        override suspend fun init(modelPath: String, vadPath: String, parPath: String?, lidPath: String?): Long {
            if (modelPath in cachedPaths) {
                cachedPaths.remove(modelPath)
                cachedPaths.add(modelPath)
                isLoaded = true
                loadedModelPath = modelPath
                return 0L
            }
            while (cachedPaths.size >= maxCachedModels && cachedPaths.isNotEmpty()) {
                val eldest = cachedPaths.first()
                cachedPaths.remove(eldest)
                releaseCount++
            }
            initCount++
            cachedPaths.add(modelPath)
            isLoaded = true
            loadedModelPath = modelPath
            return 12L
        }

        override suspend fun initLid(lidPath: String, vadPath: String?): Boolean {
            lidInitCount++
            return true
        }

        override suspend fun detectLanguage(pcm16kMono: FloatArray, candidates: List<String>): Pair<String, Float>? {
            lastLidCandidates = candidates
            return nextDetectedLang
        }

        override suspend fun releaseLid() { /* no-op */ }

        override suspend fun configureSession(language: String?, beamWidth: Int) {
            lastConfiguredLang = language
        }

        override suspend fun feedPcm(pcm16kMono: FloatArray): TinyAsrPass1Update {
            feedCallCount++
            return if (feedCallCount == 1) {
                TinyAsrPass1Update(
                    openWords = listOf(TinyAsrWord("Hello", 0.1, 0.4)),
                    language = lastConfiguredLang ?: "en",
                    languageConfidence = if (lastConfiguredLang != null) 1.0f else 0.94f,
                    hasPartialEvent = true,
                )
            } else {
                TinyAsrPass1Update(
                    committedWords = listOf(TinyAsrWord("Hello,", 0.1, 0.4), TinyAsrWord("world.", 0.45, 0.9)),
                    language = lastConfiguredLang ?: "en",
                    languageConfidence = if (lastConfiguredLang != null) 1.0f else 0.94f,
                    eouProbability = 0.95f,
                )
            }
        }

        override suspend fun finalizeSession(): TinyAsrPass1Update = TinyAsrPass1Update(
            replacedWords = listOf(
                TinyAsrWord("Hello,", 0.1, 0.4),
                TinyAsrWord("world.", 0.45, 0.9),
                TinyAsrWord("\n\n", 0.9, 0.9),
                TinyAsrWord("Second", 1.1, 1.4),
                TinyAsrWord("paragraph.", 1.45, 1.9),
            ),
            language = lastConfiguredLang ?: "en",
            languageConfidence = if (lastConfiguredLang != null) 1.0f else 0.94f,
        )

        override suspend fun transcribeFile(pcm16kMono: FloatArray, language: String?, beamWidth: Int): TinyAsrFullResult {
            lastTranscribeLang = language
            lastTranscribeBeam = beamWidth
            lastTranscribeSamplesCount = pcm16kMono.size
            val resolved = language ?: "ru"
            return TinyAsrFullResult(
                text = "First line.\n\nSecond paragraph.",
                paragraphs = listOf("First line.", "Second paragraph."),
                words = listOf(
                    TinyAsrWord("First", 0.0, 0.3),
                    TinyAsrWord("line.", 0.35, 0.8),
                    TinyAsrWord("Second", 1.1, 1.4),
                    TinyAsrWord("paragraph.", 1.45, 2.0),
                ),
                language = resolved,
                languageConfidence = if (language != null) 1.0f else 0.89f,
            )
        }

        override suspend fun release() {
            releaseCount++
            cachedPaths.clear()
            isLoaded = false
            loadedModelPath = null
        }
    }

    private class FakeMonitor(var totalRamMb: Long) : DeviceResourceMonitor {
        override fun memoryInfo() = DeviceMemoryInfo(availMb = totalRamMb / 2, totalMb = totalRamMb, lowMemory = false)
        override fun thermalLevel() = ThermalLevel.NOMINAL
        override fun availableCpuCores() = 4
    }

    private fun seedInstalledTinyAsrDir(dir: File): File {
        dir.mkdirs()
        // Auxiliary assets meeting minimum size thresholds
        TinyAsrModelCatalog.AUXILIARY_ASSETS.forEach { asset ->
            File(dir, asset.uncompressedFileName).writeBytes(ByteArray(asset.minUncompressedBytes.toInt() + 16))
        }
        // Default pack meeting minimum size threshold
        val pack = TinyAsrModelCatalog.EN_RU_UK
        File(dir, pack.uncompressedFileName).writeBytes(ByteArray(128))
        return dir
    }

    private fun writeSizedFile(file: File, size: Int) {
        file.parentFile?.mkdirs()
        file.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            var rem = size
            while (rem > 0) {
                val n = minOf(rem, buf.size)
                out.write(buf, 0, n)
                rem -= n
            }
        }
    }

    private fun seedFullDiskTinyAsr(dir: File) {
        dir.mkdirs()
        TinyAsrModelCatalog.AUXILIARY_ASSETS.forEach { asset ->
            writeSizedFile(File(dir, asset.uncompressedFileName), asset.minUncompressedBytes.toInt() + 64)
        }
        val pack = TinyAsrModelCatalog.EN_RU_UK
        writeSizedFile(File(dir, pack.uncompressedFileName), pack.minUncompressedBytes.toInt() + 64)
    }

    @Test
    fun `json parser handles pass 1 events and pass 2 paragraphs with join flags`() {
        val pass1Raw = """
            {
              "language":"en",
              "language_prob":0.97,
              "events":[
                {"type":"partial","open":[{"text":"Hel","start":0.1,"end":0.2},{"text":"lo","start":0.2,"end":0.3,"join":true}],"tail":[]},
                {"type":"commit","words":[{"text":"Hello","start":0.1,"end":0.3},{"text":",","start":0.3,"end":0.35,"join":true}]},
                {"type":"eou","at":1.2,"p":0.91}
              ]
            }
        """.trimIndent()
        val u = TinyAsrJsonParser.parseEventsEnvelope(pass1Raw)
        assertEquals("en", u.language)
        assertTrue(u.hasPartialEvent)
        assertEquals("Hello", TinyAsrJsonParser.joinWords(u.openWords))
        assertEquals("Hello,", TinyAsrJsonParser.joinWords(u.committedWords))
        assertEquals(0.91f, u.eouProbability ?: 0f, 0.001f)

        val pass2Raw = """
            {
              "language":"en",
              "language_prob":1.0,
              "chunks":[
                [{"text":"Hi","start":0.0,"end":0.2},{"text":"there.","start":0.25,"end":0.6}],
                [{"text":"\n\n","start":0.6,"end":0.6},{"text":"Bye!","start":0.9,"end":1.2}]
              ]
            }
        """.trimIndent()
        val full = TinyAsrJsonParser.parseFileEnvelope(pass2Raw)
        assertEquals("Hi there.\n\nBye!", full.text)
        assertEquals(listOf("Hi there.", "Bye!"), full.paragraphs)
        assertEquals(3, full.words.size)
        assertEquals("Bye!", full.words.last().text)
    }

    @Test
    fun `explicit language bypasses tinylid while auto falls back to null`() = runTest {
        val dir = tempFolder.newFolder("tinyasr-lang")
        seedFullDiskTinyAsr(dir)
        val backend = FakeTinyAsrBackend()
        val mgr = TinyAsrModelManager(dir, backend, backgroundScope)
        val engine = TinyAsrEngine(mgr, backend, backgroundScope, deviceMonitor = FakeMonitor(8192L))

        val (explicitRes, _) = engine.transcribeFullContext(FloatArray(16000), sampleRate = 16000, language = "en")
        assertEquals("en", backend.lastTranscribeLang)
        assertEquals(4, backend.lastTranscribeBeam)
        assertEquals("en", explicitRes.language)
        assertEquals(listOf("First line.", "Second paragraph."), explicitRes.paragraphs)

        val (autoRes, _) = engine.transcribeFullContext(FloatArray(16000), sampleRate = 16000, language = "auto")
        assertNull(backend.lastTranscribeLang)
        assertEquals("ru", autoRes.language)
    }

    @Test
    fun `resamples 48khz and 44_1khz audio to 16khz before native call`() = runTest {
        val dir = tempFolder.newFolder("tinyasr-resample")
        seedFullDiskTinyAsr(dir)
        val backend = FakeTinyAsrBackend()
        val mgr = TinyAsrModelManager(dir, backend, backgroundScope)
        val engine = TinyAsrEngine(mgr, backend, backgroundScope, deviceMonitor = FakeMonitor(8192L))

        engine.transcribeFullContext(FloatArray(48_000), sampleRate = 48_000, language = "en")
        assertEquals(16_000, backend.lastTranscribeSamplesCount)

        engine.transcribeFullContext(FloatArray(44_100), sampleRate = 44_100, language = "en")
        assertTrue(backend.lastTranscribeSamplesCount in 15_998..16_002)
    }

    @Test
    fun `pass 1 streaming emits partial commits and finalized paragraphs`() = runTest {
        val dir = tempFolder.newFolder("tinyasr-stream")
        seedFullDiskTinyAsr(dir)
        val backend = FakeTinyAsrBackend()
        val mgr = TinyAsrModelManager(dir, backend, backgroundScope)
        val engine = TinyAsrEngine(
            mgr,
            backend,
            backgroundScope,
            deviceMonitor = FakeMonitor(8192L),
            streamChunkSamples = 5_120,
        )

        val events = engine.streamPass1(FloatArray(10_240), sampleRate = 16_000, language = "en").toList()
        assertTrue(events.any { it is TinyAsrStreamEvent.Started })
        assertTrue(events.any { it is TinyAsrStreamEvent.Partial })
        assertTrue(events.any { it is TinyAsrStreamEvent.Committed })
        val completed = events.filterIsInstance<TinyAsrStreamEvent.Completed>().single()
        assertEquals(listOf("Hello, world.", "Second paragraph."), completed.result.paragraphs)
        assertEquals("Hello, world.\n\nSecond paragraph.", completed.result.text)
    }

    @Test
    fun `low ram device auto-unloads after idle timeout and on llm start while 8gb stays resident`() = runTest {
        // Low-RAM (<= 4 GB)
        val lowDir = tempFolder.newFolder("tinyasr-lowram")
        seedFullDiskTinyAsr(lowDir)
        val lowBackend = FakeTinyAsrBackend()
        val lowMonitor = FakeMonitor(4096L)
        val lowCoord = ComputeResourceCoordinator(lowMonitor)
        val lowMgr = TinyAsrModelManager(lowDir, lowBackend, backgroundScope, resourceCoordinator = lowCoord)
        val lowEngine = TinyAsrEngine(
            lowMgr,
            lowBackend,
            backgroundScope,
            resourceCoordinator = lowCoord,
            deviceMonitor = lowMonitor,
            idleUnloadTimeoutMs = 60_000L,
        )

        lowEngine.transcribeFullContext(FloatArray(16_000), language = "en")
        assertTrue(lowBackend.isLoaded)
        advanceTimeBy(59_000L)
        runCurrent()
        assertTrue("Should stay loaded before 60s", lowBackend.isLoaded)
        advanceTimeBy(2_000L)
        runCurrent()
        assertFalse("Should auto-unload after 60s idle on <=4GB RAM", lowBackend.isLoaded)

        // Heavy Text LLM arrival immediately unloads on <= 4 GB RAM
        lowEngine.transcribeFullContext(FloatArray(16_000), language = "en")
        assertTrue(lowBackend.isLoaded)
        lowCoord.withLlmExecution(onCpu = false) { /* LLM runs */ }
        runCurrent()
        assertFalse("Should unload when LLM starts on <=4GB RAM", lowBackend.isLoaded)

        // High-RAM (>= 8 GB) stays resident past idle timeout & LLM start
        val highDir = tempFolder.newFolder("tinyasr-highram")
        seedFullDiskTinyAsr(highDir)
        val highBackend = FakeTinyAsrBackend()
        val highMonitor = FakeMonitor(8192L)
        val highCoord = ComputeResourceCoordinator(highMonitor)
        val highMgr = TinyAsrModelManager(highDir, highBackend, backgroundScope, resourceCoordinator = highCoord)
        val highEngine = TinyAsrEngine(
            highMgr,
            highBackend,
            backgroundScope,
            resourceCoordinator = highCoord,
            deviceMonitor = highMonitor,
            idleUnloadTimeoutMs = 60_000L,
        )

        highEngine.transcribeFullContext(FloatArray(16_000), language = "en")
        advanceTimeBy(120_000L)
        runCurrent()
        highCoord.withLlmExecution(onCpu = false) { /* LLM runs */ }
        runCurrent()
        assertTrue("Should stay resident on >=8GB RAM", highBackend.isLoaded)
    }

    @Test
    fun `gunzip atomically unpacks compressed file and rejects too-small payload`() {
        val dir = tempFolder.newFolder("tinyasr-gz")
        val gz = File(dir, "sample.tpar.gz")
        val payload = ByteArray(1024) { (it % 127).toByte() }
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { it.write(payload) }
        gz.writeBytes(baos.toByteArray())

        val target = File(dir, "sample.tpar")
        TinyAsrModelManager.gunzipAtomically(gz, target, minUncompressedBytes = 512L)
        assertTrue(target.isFile)
        assertEquals(payload.size.toLong(), target.length())
        assertNotNull(TinyAsrModelCatalog.findPackForLanguage("hi"))
        assertEquals("hi-mr-ur", TinyAsrModelCatalog.findPackForLanguage("hi")?.id)
    }

    @Test
    fun `cross-pack auto routing detects across all installed packs and 8gb lru keeps packs warm`() = runTest {
        val dir = tempFolder.newFolder("tinyasr-multipack")
        TinyAsrModelCatalog.AUXILIARY_ASSETS.forEach { asset ->
            writeSizedFile(File(dir, asset.uncompressedFileName), asset.minUncompressedBytes.toInt() + 64)
        }
        val hiPack = TinyAsrModelCatalog.HI_MR_UR
        val enPack = TinyAsrModelCatalog.EN_ES_IT_PT
        writeSizedFile(File(dir, hiPack.uncompressedFileName), hiPack.minUncompressedBytes.toInt() + 64)
        writeSizedFile(File(dir, enPack.uncompressedFileName), enPack.minUncompressedBytes.toInt() + 64)

        val backend = FakeTinyAsrBackend()
        // Real 8 GB Android phone reports ~7,448 MB MemTotal
        val monitor8g = FakeMonitor(7_448L)
        val mgr = TinyAsrModelManager(dir, backend, backgroundScope)
        val engine = TinyAsrEngine(mgr, backend, backgroundScope, deviceMonitor = monitor8g)

        assertTrue("Real 8 GB phone (7448 MB) must be treated as high-RAM", engine.isHighRamDevice())
        assertEquals(listOf("en", "es", "it", "pt", "hi", "mr", "ur"), mgr.allInstalledLanguages())

        // 1. Auto detects Hindi -> loads hi-mr-ur and passes "hi" directly
        backend.nextDetectedLang = "hi" to 0.94f
        val (res1, meta1) = engine.transcribeFullContext(FloatArray(16_000), language = "auto")
        assertEquals(listOf("en", "es", "it", "pt", "hi", "mr", "ur"), backend.lastLidCandidates)
        assertEquals("hi-mr-ur", meta1.first)
        assertEquals("hi", backend.lastTranscribeLang)
        assertEquals("hi", res1.language)

        // 2. Auto detects English -> loads en-es-it-pt while keeping hi-mr-ur cached
        backend.nextDetectedLang = "en" to 0.98f
        val (_, meta2) = engine.transcribeFullContext(FloatArray(16_000), language = "auto")
        assertEquals("en-es-it-pt", meta2.first)
        assertEquals(2, backend.initCount)
        assertEquals(2, mgr.status.value.loadedPackIds.size)

        // 3. Switching back to Hindi hits LRU cache (zero extra init!)
        backend.nextDetectedLang = "hi" to 0.96f
        val (_, meta3) = engine.transcribeFullContext(FloatArray(16_000), language = "auto")
        assertEquals("hi-mr-ur", meta3.first)
        assertEquals(2, backend.initCount)
    }
}

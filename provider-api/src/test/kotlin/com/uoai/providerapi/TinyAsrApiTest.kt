package com.uoai.providerapi

import com.uoai.asr.AsrModelManager
import com.uoai.asr.DefaultAsrEngine
import com.uoai.asr.FileAsrModelRepository
import com.uoai.asr.FileAsrSettingsRepository
import com.uoai.asr.engines.TinyAsrEngine
import com.uoai.asr.engines.TinyAsrModelCatalog
import com.uoai.asr.engines.TinyAsrModelManager
import com.uoai.asr.runtime.MockAsrRuntime
import com.uoai.asr.runtime.TinyAsrBackend
import com.uoai.asr.runtime.TinyAsrFullResult
import com.uoai.asr.runtime.TinyAsrPass1Update
import com.uoai.asr.runtime.TinyAsrWord
import com.uoai.clients.AuthenticatedClient
import com.uoai.clients.ClientPermissions
import com.uoai.clients.ClientRegistry
import com.uoai.core.resources.DeviceMemoryInfo
import com.uoai.core.resources.DeviceResourceMonitor
import com.uoai.core.resources.ThermalLevel
import com.uoai.inference.DefaultInferenceEngine
import com.uoai.inference.FileModelRepository
import com.uoai.inference.ModelManager
import com.uoai.inference.runtime.MockInferenceRuntime
import com.uoai.providerapi.dto.AudioModelsResponse
import com.uoai.providerapi.dto.AudioProvidersResponse
import com.uoai.providerapi.dto.TranscriptionResponse
import io.ktor.client.request.*
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class TinyAsrApiTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val json = Json { ignoreUnknownKeys = true }

    @After fun tearDown() { scope.cancel() }
    @get:Rule val tmp = TemporaryFolder()

    private val registry = object : ClientRegistry {
        override suspend fun authenticate(bearerToken: String) = when (bearerToken) {
            "tok" -> AuthenticatedClient(
                "client-1",
                ClientPermissions(speechToText = true, streaming = true, asrModelControl = true),
            )
            else -> null
        }
    }

    private class FakeBackend : TinyAsrBackend {
        override var isLoaded: Boolean = false
        override var loadedModelPath: String? = null
        override val loadedModelPaths: Set<String>
            get() = loadedModelPath?.let { setOf(it) } ?: emptySet()
        override val supportedLanguages: List<String> = listOf("en", "ru", "uk")
        var lastLang: String? = "__unset__"
        var lastBeam: Int = -1
        var feedCount = 0

        override fun setMaxCachedModels(maxModels: Int) { /* no-op */ }
        override suspend fun initLid(lidPath: String, vadPath: String?): Boolean = true
        override suspend fun detectLanguage(pcm16kMono: FloatArray, candidates: List<String>): Pair<String, Float>? = null
        override suspend fun releaseLid() { /* no-op */ }

        override suspend fun init(modelPath: String, vadPath: String, parPath: String?, lidPath: String?): Long {
            isLoaded = true
            loadedModelPath = modelPath
            return 10L
        }

        override suspend fun configureSession(language: String?, beamWidth: Int) {
            lastLang = language
            lastBeam = beamWidth
            feedCount = 0
        }

        override suspend fun feedPcm(pcm16kMono: FloatArray): TinyAsrPass1Update {
            feedCount++
            return if (feedCount == 1) {
                TinyAsrPass1Update(
                    openWords = listOf(TinyAsrWord("Live", 0.0, 0.25), TinyAsrWord("dictation", 0.3, 0.6)),
                    language = lastLang ?: "en",
                    languageConfidence = 0.99f,
                    hasPartialEvent = true,
                )
            } else {
                TinyAsrPass1Update(
                    committedWords = listOf(TinyAsrWord("Live", 0.0, 0.25), TinyAsrWord("dictation.", 0.3, 0.6)),
                    language = lastLang ?: "en",
                    languageConfidence = 0.99f,
                )
            }
        }

        override suspend fun finalizeSession(): TinyAsrPass1Update = TinyAsrPass1Update(
            replacedWords = listOf(
                TinyAsrWord("Live", 0.0, 0.25),
                TinyAsrWord("dictation.", 0.3, 0.6),
                TinyAsrWord("\n\n", 0.6, 0.6),
                TinyAsrWord("Done.", 0.8, 1.1),
            ),
            language = lastLang ?: "en",
            languageConfidence = 0.99f,
        )

        override suspend fun transcribeFile(pcm16kMono: FloatArray, language: String?, beamWidth: Int): TinyAsrFullResult {
            lastLang = language
            lastBeam = beamWidth
            return TinyAsrFullResult(
                text = "Hello Telegram TinyASR.\n\nSecond paragraph here.",
                paragraphs = listOf("Hello Telegram TinyASR.", "Second paragraph here."),
                words = listOf(
                    TinyAsrWord("Hello", 0.0, 0.25),
                    TinyAsrWord("Telegram", 0.3, 0.7),
                    TinyAsrWord("TinyASR.", 0.75, 1.2),
                    TinyAsrWord("Second", 1.5, 1.8),
                    TinyAsrWord("paragraph", 1.85, 2.2),
                    TinyAsrWord("here.", 2.25, 2.5),
                ),
                language = language ?: "en",
                languageConfidence = if (language != null) 1.0f else 0.91f,
            )
        }

        override suspend fun release() {
            isLoaded = false
            loadedModelPath = null
        }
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

    private fun seedInstalledTinyAsr(dir: File) {
        TinyAsrModelCatalog.AUXILIARY_ASSETS.forEach { asset ->
            writeSizedFile(File(dir, asset.uncompressedFileName), asset.minUncompressedBytes.toInt() + 16)
        }
        val pack = TinyAsrModelCatalog.EN_RU_UK
        writeSizedFile(File(dir, pack.uncompressedFileName), pack.minUncompressedBytes.toInt() + 16)
    }

    private fun sampleWavBytes(durationSamples: Int = 16_000): ByteArray {
        val dataSize = durationSamples * 2
        val bb = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(36 + dataSize)
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        bb.put("fmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16)
        bb.putShort(1)
        bb.putShort(1)
        bb.putInt(16_000)
        bb.putInt(32_000)
        bb.putShort(2)
        bb.putShort(16)
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(dataSize)
        return bb.array()
    }

    @Test
    fun `tinyasr supports pass 2 json, pass 1 sse streaming, explicit language bypass, and load unload`() = testApplication {
        val tinyDir = tmp.newFolder("tinyasr")
        seedInstalledTinyAsr(tinyDir)
        val fakeBackend = FakeBackend()
        val monitor = object : DeviceResourceMonitor {
            override fun memoryInfo() = DeviceMemoryInfo(4096L, 8192L, false)
            override fun thermalLevel() = ThermalLevel.NOMINAL
            override fun availableCpuCores() = 4
        }
        val tinyMgr = TinyAsrModelManager(tinyDir, fakeBackend, scope)
        val tinyEngine = TinyAsrEngine(tinyMgr, fakeBackend, scope, deviceMonitor = monitor)

        val llmEngine = DefaultInferenceEngine(ModelManager(FileModelRepository(tmp.newFolder()), MockInferenceRuntime()), MockInferenceRuntime(), scope)
        val asrSettings = FileAsrSettingsRepository(File(tmp.newFolder(), "asr_settings.json"))
        val asrRt = MockAsrRuntime()
        val asrMgr = AsrModelManager(FileAsrModelRepository(tmp.newFolder()), asrRt, asrSettings, scope)
        val asrEngine = DefaultAsrEngine(asrMgr, asrRt, asrSettings, scope)

        application {
            providerApi(
                engine = llmEngine,
                registry = registry,
                asrEngine = asrEngine,
                asrModelManager = asrMgr,
                asrSettingsProvider = { asrSettings.settings.value },
                asrTempStore = AsrTempFileStore(tmp.newFolder()),
                tinyAsrEngine = tinyEngine,
                tinyAsrModelManager = tinyMgr,
            )
        }

        // 1. /v1/audio/providers & /v1/audio/models expose TinyASR
        val providersBody = client.get("/v1/audio/providers") {
            header(HttpHeaders.Authorization, "Bearer tok")
        }.bodyAsText()
        val providers = json.decodeFromString<AudioProvidersResponse>(providersBody)
        assertTrue(providers.data.any { it.id == "tinyasr" && it.ready })

        val modelsBody = client.get("/v1/audio/models") {
            header(HttpHeaders.Authorization, "Bearer tok")
        }.bodyAsText()
        val models = json.decodeFromString<AudioModelsResponse>(modelsBody)
        assertTrue(models.data.any { it.id == "tinyasr-en-ru-uk" && it.installed && it.provider == "tinyasr" })

        // 2. Load TinyASR pack
        val loadResp = client.post("/v1/audio/models/load") {
            header(HttpHeaders.Authorization, "Bearer tok")
            contentType(ContentType.Application.Json)
            setBody("""{"model":"tinyasr-en-ru-uk"}""")
        }
        assertEquals(HttpStatusCode.OK, loadResp.status)
        assertTrue(fakeBackend.isLoaded)

        // 3. Pass 2 non-streaming JSON (stream=false) with explicit language bypass
        val pass2Resp = client.post("/v1/audio/transcriptions") {
            header(HttpHeaders.Authorization, "Bearer tok")
            setBody(
                MultiPartFormDataContent(
                    formData {
                        append("provider", "tinyasr")
                        append("model", "tinyasr-en-ru-uk")
                        append("language", "en")
                        append("stream", "false")
                        append("file", sampleWavBytes(), Headers.build {
                            append(HttpHeaders.ContentType, "audio/wav")
                            append(HttpHeaders.ContentDisposition, "filename=\"test.wav\"")
                        })
                    },
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, pass2Resp.status)
        val parsed = json.decodeFromString<TranscriptionResponse>(pass2Resp.bodyAsText())
        assertEquals("tinyasr", parsed.provider)
        assertEquals("en", parsed.language)
        assertEquals("en", fakeBackend.lastLang)
        assertEquals(4, fakeBackend.lastBeam)
        assertEquals(listOf("Hello Telegram TinyASR.", "Second paragraph here."), parsed.paragraphs)
        assertEquals(6, parsed.words?.size)

        // 4. Pass 1 SSE streaming (stream=true) with language=auto (triggers tinylid -> null)
        val sseResp = client.post("/v1/audio/transcriptions") {
            header(HttpHeaders.Authorization, "Bearer tok")
            setBody(
                MultiPartFormDataContent(
                    formData {
                        append("provider", "tinyasr")
                        append("model", "en-ru-uk")
                        append("language", "auto")
                        append("stream", "true")
                        append("file", sampleWavBytes(16_000), Headers.build {
                            append(HttpHeaders.ContentType, "audio/wav")
                            append(HttpHeaders.ContentDisposition, "filename=\"live.wav\"")
                        })
                    },
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, sseResp.status)
        assertTrue(sseResp.contentType()?.match(ContentType.Text.EventStream) == true)
        val sseBody = sseResp.bodyAsText()
        assertNull("language=auto should pass null to JNI so tinylid runs", fakeBackend.lastLang)
        assertTrue(sseBody.contains("audio.transcription.start"))
        assertTrue(sseBody.contains("audio.transcription.partial"))
        assertTrue(sseBody.contains("audio.transcription.done"))
        assertTrue(sseBody.contains("Live dictation."))
        assertTrue(sseBody.contains("data: [DONE]"))

        // 5. Unload frees handle
        val unloadResp = client.post("/v1/audio/models/unload") {
            header(HttpHeaders.Authorization, "Bearer tok")
            contentType(ContentType.Application.Json)
            setBody("""{}""")
        }
        assertEquals(HttpStatusCode.OK, unloadResp.status)
        assertFalse(fakeBackend.isLoaded)
    }
}

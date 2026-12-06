package com.uoai.providerapi

import com.uoai.clients.AuthenticatedClient
import com.uoai.clients.ClientPermissions
import com.uoai.clients.ClientRegistry
import com.uoai.inference.DefaultInferenceEngine
import com.uoai.inference.FileModelRepository
import com.uoai.inference.InferenceSettings
import com.uoai.inference.ModelManager
import com.uoai.inference.runtime.MockInferenceRuntime
import com.uoai.providerapi.dto.TtsModelControlResponseDto
import com.uoai.providerapi.dto.TtsModelsResponseDto
import com.uoai.providerapi.dto.TtsRecommendationResponseDto
import com.uoai.tts.DefaultTtsEngine
import com.uoai.tts.MockTtsProvider
import com.uoai.tts.TtsModelCatalog
import com.uoai.tts.TtsModelManager
import com.uoai.tts.audio.TtsAudioUtils
import com.uoai.tts.hardware.TtsHardwareDetector
import com.uoai.tts.hardware.TtsHardwareSnapshot
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class TtsApiTest {
    @get:Rule val tmp = TemporaryFolder()

    private var userPerms = ClientPermissions(textToSpeech = true, streaming = true, ttsModelControl = false)
    private var adminPerms = ClientPermissions(textToSpeech = true, streaming = true, ttsModelControl = true)

    private val registry = object : ClientRegistry {
        override suspend fun authenticate(bearerToken: String): AuthenticatedClient? = when (bearerToken) {
            "user-tok" -> AuthenticatedClient("c1", userPerms)
            "admin-tok" -> AuthenticatedClient("c2", adminPerms)
            else -> null
        }
    }

    private fun hardware(availMb: Long = 1600L) = TtsHardwareSnapshot(
        totalSystemRamMb = 7448L,
        availableSystemRamMb = availMb,
        usedSystemRamMb = 7448L - availMb,
        lowMemoryFlag = false,
        processRssMb = 128L,
        processPeakRssMb = 148L,
        nativeHeapAllocatedMb = 32L,
        gpuAvailable = true,
        gpuName = "Unified SoC GPU (mt6893)",
        gpuVendor = "ARM Mali / MediaTek",
        dedicatedVramTotalMb = null,
        dedicatedVramAvailableMb = null,
        gpuComputeCapability = "OpenCL · Vulkan · NNAPI",
        osDescription = "Android 13 (API 33)",
        cpuArchitecture = "arm64-v8a (FP16, INT8 SDOT)",
        cpuPerformanceCores = 4,
        supportsArmInt8DotProd = true,
        supportsArmFp16 = true,
        activeExecutionBackend = "CPU (ONNX Runtime ARM64)",
        cudaAvailable = false,
    )

    @Test fun ttsEndpointsModelsRecommendLoadSpeechStreamAndPermissions() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val llmDir = tmp.newFolder()
        val ttsDir = tmp.newFolder()
        val hiPreset = TtsModelCatalog.findById("piper-hi-pratham-int8")!!
        val hiModelDir = File(ttsDir, hiPreset.id).apply { mkdirs() }
        File(hiModelDir, "hi_IN-pratham-medium.onnx").writeBytes(ByteArray(1024))
        File(hiModelDir, "tokens.txt").writeText("a 1\n")

        val hwDetector = object : TtsHardwareDetector {
            var snap = hardware(availMb = 1600L)
            override fun inspect(): TtsHardwareSnapshot = snap
        }
        val ttsProvider = MockTtsProvider(chunkDelayMs = 2L)
        val ttsMgr = TtsModelManager(ttsDir, ttsProvider, hwDetector, scope, verifySha256OnDownload = false)
        val ttsEngine = DefaultTtsEngine(ttsMgr, ttsProvider, scope)

        val rt = MockInferenceRuntime()
        val llmMgr = ModelManager(FileModelRepository(llmDir), rt)
        val llmEng = DefaultInferenceEngine(llmMgr, rt, scope, { _, _ -> })

        try {
            testApplication {
                application {
                    providerApi(
                        engine = llmEng,
                        registry = registry,
                        settingsProvider = { InferenceSettings() },
                        ttsEngine = ttsEngine,
                        ttsModelManager = ttsMgr,
                    )
                }

                // 1. Hardware & model list
                val modelsResp = client.get("/v1/audio/tts/models") {
                    header(HttpHeaders.Authorization, "Bearer user-tok")
                }
                assertEquals(HttpStatusCode.OK, modelsResp.status)
                val modelsDto = ApiJson.decodeFromString<TtsModelsResponseDto>(modelsResp.bodyAsText())
                assertEquals(1600L, modelsDto.hardware.availableRamMb)
                assertTrue(modelsDto.data.any { it.id == "piper-hi-pratham-int8" && it.installed })

                // 2. Recommendation endpoint
                val recResp = client.get("/v1/audio/tts/recommend?family=kokoro_v1_0") {
                    header(HttpHeaders.Authorization, "Bearer user-tok")
                }
                assertEquals(HttpStatusCode.OK, recResp.status)
                val recDto = ApiJson.decodeFromString<TtsRecommendationResponseDto>(recResp.bodyAsText())
                assertEquals("kokoro-multilang-v1_0-int8", recDto.recommendedPresetId)

                // 3. Load blocked for non-admin client
                val forbiddenLoad = client.post("/v1/audio/tts/models/load") {
                    header(HttpHeaders.Authorization, "Bearer user-tok")
                    contentType(ContentType.Application.Json)
                    setBody("""{"model_id":"piper-hi-pratham-int8"}""")
                }
                assertEquals(HttpStatusCode.Forbidden, forbiddenLoad.status)

                // 4. Memory guard refuses load when RAM critically low
                hwDetector.snap = hardware(availMb = 64L)
                val oomLoad = client.post("/v1/audio/tts/models/load") {
                    header(HttpHeaders.Authorization, "Bearer admin-tok")
                    contentType(ContentType.Application.Json)
                    setBody("""{"model_id":"piper-hi-pratham-int8"}""")
                }
                assertEquals(HttpStatusCode.ServiceUnavailable, oomLoad.status)

                // 5. Restore RAM and load successfully
                hwDetector.snap = hardware(availMb = 1600L)
                val loadOk = client.post("/v1/audio/tts/models/load") {
                    header(HttpHeaders.Authorization, "Bearer admin-tok")
                    contentType(ContentType.Application.Json)
                    setBody("""{"model_id":"piper-hi-pratham-int8"}""")
                }
                assertEquals(HttpStatusCode.OK, loadOk.status)
                val loadDto = ApiJson.decodeFromString<TtsModelControlResponseDto>(loadOk.bodyAsText())
                assertEquals("piper-hi-pratham-int8", loadDto.modelId)

                // 6. Synthesize WAV non-streaming
                val speechResp = client.post("/v1/audio/speech") {
                    header(HttpHeaders.Authorization, "Bearer user-tok")
                    contentType(ContentType.Application.Json)
                    setBody("""{"model":"piper-hi-pratham-int8","input":"नमस्ते दुनिया","language":"hi","response_format":"wav"}""")
                }
                assertEquals(HttpStatusCode.OK, speechResp.status)
                assertNotNull(speechResp.headers["X-UOAI-TTS-TTFA-Ms"])
                val wavBytes = speechResp.bodyAsBytes()
                val (samples, sr) = TtsAudioUtils.decodeWavBytes(wavBytes)
                assertTrue(TtsAudioUtils.validateAudio(samples, sr).valid)

                // 7. Streaming PCM synthesis
                val streamResp = client.post("/v1/audio/speech") {
                    header(HttpHeaders.Authorization, "Bearer user-tok")
                    contentType(ContentType.Application.Json)
                    setBody("""{"input":"Streaming audio test","language":"hi","response_format":"pcm","stream":true}""")
                }
                assertEquals(HttpStatusCode.OK, streamResp.status)
                assertTrue(streamResp.bodyAsBytes().size > 2000)

                // 8. Reject voice cloning on non-cloning Piper model
                val cloneWav = Base64.getEncoder().encodeToString(wavBytes)
                val badClone = client.post("/v1/audio/speech") {
                    header(HttpHeaders.Authorization, "Bearer user-tok")
                    contentType(ContentType.Application.Json)
                    setBody("""{"input":"Test","language":"hi","reference_audio_base64":"$cloneWav"}""")
                }
                assertEquals(HttpStatusCode.BadRequest, badClone.status)

                // 9. Permission enforcement for textToSpeech = false
                userPerms = ClientPermissions(textToSpeech = false)
                val deniedResp = client.post("/v1/audio/speech") {
                    header(HttpHeaders.Authorization, "Bearer user-tok")
                    contentType(ContentType.Application.Json)
                    setBody("""{"input":"Blocked"}""")
                }
                assertEquals(HttpStatusCode.Forbidden, deniedResp.status)
            }
        } finally {
            scope.cancel()
        }
    }
}

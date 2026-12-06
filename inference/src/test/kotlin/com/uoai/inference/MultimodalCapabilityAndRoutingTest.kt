package com.uoai.inference

import com.uoai.inference.runtime.GenerationParams
import com.uoai.inference.runtime.MockInferenceRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream

class MultimodalCapabilityAndRoutingTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `non-gemma4 model strictly disables video even if vision or video flags are set`() = runBlocking {
        val rt = MockInferenceRuntime(
            visionCapable = true,
            videoCapable = true,
            simulateGemma4 = false,
        )
        val mgr = ModelManager(FileModelRepository(tmp.newFolder()), rt)
        mgr.importModel("Qwen3.5-0.8B_int8.litertlm", ByteArrayInputStream(ByteArray(11 * 1024 * 1024)))
        mgr.load()

        val caps = mgr.status.value.capabilities
        assertFalse(caps.isGemma4)
        assertFalse(caps.video)
        assertTrue(caps.videoUnsupportedReason?.contains("Gemma 4") == true)
    }

    @Test
    fun `gemma4 model without native video metadata disables video with clear reason`() = runBlocking {
        val rt = MockInferenceRuntime(
            audioCapable = true,
            visionCapable = true,
            videoCapable = false,
            simulateGemma4 = true,
        )
        val mgr = ModelManager(FileModelRepository(tmp.newFolder()), rt)
        mgr.importModel("gemma-4-E2B-it.litertlm", ByteArrayInputStream(ByteArray(11 * 1024 * 1024)))
        mgr.load()

        val caps = mgr.status.value.capabilities
        assertTrue(caps.isGemma4)
        assertTrue(caps.vision)
        assertTrue(caps.audio)
        assertFalse(caps.video)
        assertTrue(caps.videoUnsupportedReason?.contains("native video") == true)
    }

    @Test
    fun `verified gemma4 model enables vision video and routes frames through engine`() = runBlocking {
        val rt = MockInferenceRuntime(
            audioCapable = true,
            visionCapable = true,
            videoCapable = true,
            simulateGemma4 = true,
        )
        val mgr = ModelManager(FileModelRepository(tmp.newFolder()), rt)
        mgr.importModel("gemma-4-E4B-it.litertlm", ByteArrayInputStream(ByteArray(11 * 1024 * 1024)))
        mgr.load()

        val caps = mgr.status.value.capabilities
        assertTrue(caps.isGemma4)
        assertTrue(caps.vision)
        assertTrue(caps.video)

        val engine = DefaultInferenceEngine(mgr, rt, scope)
        val out = engine.generate(
            InferenceRequest(
                requestId = "vid-1",
                clientId = "dashboard_chats",
                modelId = "gemma-4-e4b",
                messages = listOf(ChatMessage("user", "What happens at 00:02?")),
                params = GenerationParams(),
                images = listOf(
                    MultimodalImageInput(byteArrayOf(1, 2, 3), "[Video Frame 1 @ 00:00.5]"),
                    MultimodalImageInput(byteArrayOf(4, 5, 6), "[Video Frame 2 @ 00:02.0]"),
                ),
            ),
        )
        assertTrue(out.contains("[mock-vision 2frames]"))
        assertTrue(out.contains("00:02"))
    }

    @Test
    fun `image request on text-only runtime fails with UnsupportedOperationException`() = runBlocking {
        val rt = MockInferenceRuntime(visionCapable = false)
        val mgr = ModelManager(FileModelRepository(tmp.newFolder()), rt)
        mgr.importModel("qwen3_0.6b_nothink_q4_block32_ekv1280.litertlm", ByteArrayInputStream(ByteArray(11 * 1024 * 1024)))
        mgr.load()

        val engine = DefaultInferenceEngine(mgr, rt, scope)
        val err = runCatching {
            engine.generate(
                InferenceRequest(
                    requestId = "img-fail",
                    clientId = "dashboard_chats",
                    modelId = "qwen3-0.6b",
                    messages = listOf(ChatMessage("user", "Describe image")),
                    images = listOf(MultimodalImageInput(byteArrayOf(9, 8, 7))),
                ),
            )
        }.exceptionOrNull()
        assertTrue(err is UnsupportedOperationException)
    }
}

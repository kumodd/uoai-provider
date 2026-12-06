package com.uoai.inference

import com.uoai.inference.runtime.GenerationParams
import com.uoai.inference.runtime.MockInferenceRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.net.ServerSocket
import kotlin.concurrent.thread

class ModelManagerTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun fixture(): Triple<ModelManager, MockInferenceRuntime, DefaultInferenceEngine> {
        val rt = MockInferenceRuntime(tokenDelayMs = 10)
        val mgr = ModelManager(FileModelRepository(tmp.newFolder()), rt)
        return Triple(mgr, rt, DefaultInferenceEngine(mgr, rt, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)))
    }

    private fun bigStream() = ByteArrayInputStream(ByteArray(11 * 1024 * 1024))
    private fun req(id: String = "r1") =
        InferenceRequest(id, "c", "gemma-4-e2b", listOf(ChatMessage("user", "hello world")), GenerationParams())

    @Test fun rejectsTinyFile() = runTest {
        val (m, _, _) = fixture()
        m.importModel("x.litertlm", ByteArrayInputStream(ByteArray(10)))
        assertEquals(ModelState.ERROR, m.status.value.state)
        assertFalse(m.isInstalled)
    }

    @Test fun importLoadUnloadLifecycle() = runTest {
        val (m, rt, _) = fixture()
        m.importModel("gemma-4-E2B-it-int4.litertlm", bigStream())
        assertTrue(m.isInstalled)
        assertEquals("e2b", m.installedInfo()?.quantization?.lowercase())
        assertEquals("gemma-4-e2b", m.installedInfo()?.id)
        m.load(); assertEquals(ModelState.READY, m.status.value.state)
        m.load(); assertTrue(rt.isLoaded) // second load is a no-op
        m.unload(); assertFalse(rt.isLoaded)
    }

    @Test fun loadWithoutModelIsError() = runTest {
        val (m, _, _) = fixture()
        m.load()
        assertEquals(ModelState.ERROR, m.status.value.state)
    }

    @Test fun engineRefusesWhenNotReady() = runTest {
        val (_, _, e) = fixture()
        try { e.generate(req()); fail() } catch (ex: ModelNotReadyException) { }
    }

    @Test fun engineGenerates() = runBlocking {
        val (m, _, e) = fixture()
        m.importModel("gemma-4-E2B-it.litertlm", bigStream()); m.load()
        assertTrue(e.generate(req()).contains("hello world"))
    }

    @Test fun cancelDownloadAbortsBlockedSocketAndCleansPartFile() = runBlocking {
        val rt = MockInferenceRuntime()
        val repoDir = tmp.newFolder()

        val server = ServerSocket(0)
        val port = server.localPort
        val serverThread = thread(isDaemon = true) {
            runCatching {
                val sock = server.accept()
                val out = sock.getOutputStream()
                sock.soTimeout = 1000
                runCatching {
                    val buf = ByteArray(1024)
                    sock.getInputStream().read(buf)
                }
                val totalLen = 20_000_000L
                out.write(
                    ("HTTP/1.1 200 OK\r\n" +
                        "Content-Length: $totalLen\r\n" +
                        "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII),
                )
                out.write(ByteArray(128 * 1024) { 0x55 })
                out.flush()
                Thread.sleep(10_000)
                sock.close()
            }
        }

        try {
            val fileName = "qwen3_0.6b_nothink_q4_block32_ekv1280.litertlm"
            val url = "http://127.0.0.1:$port/$fileName"
            val mgr = ModelManager(
                repository = FileModelRepository(repoDir),
                runtime = rt,
                downloader = ModelDownloader(urlFor = { url }),
            )
            val part = File(repoDir, "$fileName.part")

            val dlJob = async(kotlinx.coroutines.Dispatchers.IO) {
                mgr.downloadFromHuggingFace(
                    HuggingFaceSource(repo = "litert-community/Qwen3-0.6B-int4", fileName = fileName),
                    token = null,
                )
            }
            withTimeout(3_000) {
                while (mgr.status.value.state != ModelState.DOWNLOADING || !part.exists() || part.length() == 0L) {
                    delay(20)
                }
            }
            assertEquals(fileName, mgr.status.value.downloadingFileName)

            val t0 = System.currentTimeMillis()
            assertTrue(mgr.cancelDownload())
            val res = withTimeout(2_000) { runCatching { dlJob.await() } }
            val elapsed = System.currentTimeMillis() - t0

            assertTrue("Expected immediate cancel (<2s), took ${elapsed}ms", elapsed < 2_000)
            assertTrue(res.exceptionOrNull() is CancellationException)
            assertEquals(ModelState.NOT_INSTALLED, mgr.status.value.state)
            assertNull(mgr.status.value.loadProgress)
            assertNull(mgr.status.value.downloadingFileName)
            assertNull(mgr.status.value.errorMessage)
            assertFalse("Expected cancelled .part file to be removed", part.exists())
        } finally {
            runCatching { server.close() }
            serverThread.join(500)
        }
    }
}

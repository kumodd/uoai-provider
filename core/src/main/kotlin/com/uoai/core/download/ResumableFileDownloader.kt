package com.uoai.core.download

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.contentLength
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URL
import java.nio.channels.UnresolvedAddressException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class FileDownloadException(message: String, val httpCode: Int? = null) : Exception(message)

/**
 * Resumable HTTP/HTTPS file downloader shared across LLM, ASR, and TTS model managers.
 *
 * Uses Ktor OkHttp (Android native Conscrypt TLS, Happy Eyeballs IPv4/IPv6 racing for cellular
 * 464XLAT/NAT64 networks, HTTP/2, and instant socket cancellation on coroutine abort).
 *
 * - Supports HTTP `Range` resumption via a `<target>.part` staging file.
 * - Scopes optional Bearer tokens strictly to [tokenHostSuffix] (never forwarded across CDN redirects).
 * - Enforces a minimum free-storage headroom buffer before writing bytes.
 * - Atomically replaces [target] only after transfer completeness is verified.
 */
class ResumableFileDownloader(
    private val minFreeBufferBytes: Long = 64L * 1024 * 1024,
    private val connectTimeoutMs: Int = 30_000,
    private val readTimeoutMs: Int = 60_000,
    private val client: HttpClient = sharedClient,
) {
    suspend fun download(
        urlString: String,
        target: File,
        bearerToken: String? = null,
        tokenHostSuffix: String = "huggingface.co",
        maxAttempts: Int = 3,
        connectTimeoutOverrideMs: Int? = null,
        onProgress: (downloaded: Long, total: Long?) -> Unit = { _, _ -> },
    ) {
        val attempts = maxAttempts.coerceAtLeast(1)
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                downloadOnce(
                    urlString = urlString,
                    target = target,
                    bearerToken = bearerToken,
                    tokenHostSuffix = tokenHostSuffix,
                    effectiveConnectTimeoutMs = connectTimeoutOverrideMs ?: connectTimeoutMs,
                    onProgress = onProgress,
                )
                return
            } catch (c: CancellationException) {
                throw c
            } catch (e: FileDownloadException) {
                if (e.httpCode != null && e.httpCode in 400..499) throw e
                if (++attempt >= attempts) throw e
                delay(1_000L * attempt)
            } catch (e: UnresolvedAddressException) {
                if (++attempt >= attempts) {
                    throw IOException("DNS resolution failed for ${runCatching { URL(urlString).host }.getOrDefault(urlString)}", e)
                }
                delay(1_000L * attempt)
            } catch (e: IOException) {
                if (++attempt >= attempts) {
                    val detail = e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName
                    throw IOException("Network transfer error ($detail)", e)
                }
                delay(1_000L * attempt)
            }
        }
    }

    private suspend fun downloadOnce(
        urlString: String,
        target: File,
        bearerToken: String?,
        tokenHostSuffix: String,
        effectiveConnectTimeoutMs: Int,
        onProgress: (downloaded: Long, total: Long?) -> Unit,
    ) {
        withContext(Dispatchers.IO) {
            target.parentFile?.mkdirs()
            val part = File(target.parentFile, target.name + ".part")
            var resumeFrom = if (part.exists()) part.length() else 0L
            var currentUrl = urlString
            var hops = 0

            while (true) {
                currentCoroutineContext().ensureActive()
                val parsed = URL(currentUrl)
                var nextRedirect: String? = null
                var retryWithoutRange = false

                client.prepareGet(currentUrl) {
                    timeout {
                        requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                        connectTimeoutMillis = effectiveConnectTimeoutMs.toLong()
                        socketTimeoutMillis = readTimeoutMs.toLong()
                    }
                    header(HttpHeaders.UserAgent, "UOAI-Provider/1.0 (Android)")
                    if (!bearerToken.isNullOrBlank() && parsed.host.endsWith(tokenHostSuffix)) {
                        header(HttpHeaders.Authorization, "Bearer $bearerToken")
                    }
                    if (resumeFrom > 0L) {
                        header(HttpHeaders.Range, "bytes=$resumeFrom-")
                    }
                }.execute { response ->
                    val code = response.status.value
                    if (code in 300..399) {
                        val loc = response.headers[HttpHeaders.Location]
                            ?: throw FileDownloadException("Redirect without Location header", code)
                        nextRedirect = URL(parsed, loc).toString()
                        return@execute
                    }
                    if (code == 401 || code == 403) {
                        throw FileDownloadException(
                            "Access denied (HTTP $code). Check repository permissions or token.",
                            code,
                        )
                    }
                    if (code == 416) {
                        part.delete()
                        resumeFrom = 0L
                        retryWithoutRange = true
                        return@execute
                    }
                    if (code !in 200..299) {
                        throw FileDownloadException("Download failed with HTTP $code", code)
                    }

                    val append = code == 206
                    if (!append) resumeFrom = 0L
                    val contentLength = response.contentLength()?.takeIf { it > 0L }
                    val total = contentLength?.plus(resumeFrom)
                    if (total != null) {
                        val usable = target.parentFile?.usableSpace ?: 0L
                        val needed = (total - resumeFrom).coerceAtLeast(0L)
                        if (usable > 0L && needed > usable - minFreeBufferBytes) {
                            throw FileDownloadException(
                                "Not enough free storage: needs ~${total / 1_048_576} MB, device has ${usable / 1_048_576} MB available.",
                            )
                        }
                    }

                    var done = resumeFrom
                    val channel = response.bodyAsChannel()
                    FileOutputStream(part, append).use { out ->
                        val buf = ByteArray(64 * 1024)
                        var lastReport = done
                        onProgress(done, total)
                        while (!channel.isClosedForRead) {
                            currentCoroutineContext().ensureActive()
                            val n = channel.readAvailable(buf, 0, buf.size)
                            if (n < 0) break
                            if (n == 0) continue
                            out.write(buf, 0, n)
                            done += n
                            if (done - lastReport >= 256 * 1024) {
                                onProgress(done, total)
                                lastReport = done
                            }
                        }
                        channel.closedCause?.let { cause ->
                            if (cause is CancellationException) throw cause
                            throw cause
                        }
                        out.flush()
                    }

                    currentCoroutineContext().ensureActive()
                    onProgress(done, total)
                    if (total != null && done != total) {
                        throw FileDownloadException("Incomplete download ($done / $total bytes)")
                    }
                    if (target.exists() && !target.delete()) {
                        throw FileDownloadException("Could not replace existing file ${target.name}")
                    }
                    if (!part.renameTo(target)) {
                        throw FileDownloadException("Could not finalize downloaded file ${target.name}")
                    }
                }

                if (retryWithoutRange) continue
                val redirect = nextRedirect
                if (redirect != null) {
                    if (++hops > 8) throw FileDownloadException("Too many HTTP redirects")
                    currentUrl = redirect
                    continue
                }
                break
            }
        }
    }

    companion object {
        private val sharedClient: HttpClient by lazy {
            HttpClient(OkHttp) {
                followRedirects = false
                expectSuccess = false
                install(HttpTimeout)
                engine {
                    config {
                        retryOnConnectionFailure(true)
                        followRedirects(false)
                        followSslRedirects(false)
                        connectTimeout(30_000L, TimeUnit.MILLISECONDS)
                        readTimeout(60_000L, TimeUnit.MILLISECONDS)
                    }
                }
            }
        }

        fun sha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

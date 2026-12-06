package com.uoai.inference

import com.uoai.core.download.FileDownloadException
import com.uoai.core.download.ResumableFileDownloader
import java.io.File

class DownloadException(message: String, val httpCode: Int? = null) : Exception(message)

data class HuggingFaceSource(
    val repo: String = "litert-community/gemma-4-E2B-it-litert-lm",
    val fileName: String = "gemma-4-E2B-it.litertlm",
    val revision: String = "main",
) {
    val url get() = "https://huggingface.co/$repo/resolve/$revision/$fileName"
}

/**
 * Downloads a model bundle from Hugging Face with HTTP Range resume and immediate socket
 * disconnection on coroutine cancellation.
 * Gated repositories require a user access token; open Gemma 4 / Qwen bundles do not.
 * The token is only sent to huggingface.co, never to the CDN host it redirects to.
 */
class ModelDownloader(
    private val delegate: ResumableFileDownloader = ResumableFileDownloader(minFreeBufferBytes = 64L * 1024 * 1024),
    private val urlFor: (HuggingFaceSource) -> String = { it.url },
) {
    suspend fun download(
        source: HuggingFaceSource,
        token: String?,
        target: File,
        onProgress: (downloaded: Long, total: Long?) -> Unit,
    ) {
        try {
            delegate.download(
                urlString = urlFor(source),
                target = target,
                bearerToken = token,
                tokenHostSuffix = "huggingface.co",
                onProgress = onProgress,
            )
        } catch (e: FileDownloadException) {
            val msg = if (e.httpCode == 401 || e.httpCode == 403) {
                "Access denied (${e.httpCode}). This model repository is gated: accept the license on huggingface.co and provide a valid access token."
            } else {
                e.message ?: "Download failed"
            }
            throw DownloadException(msg, e.httpCode)
        }
    }
}

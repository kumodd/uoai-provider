package com.uoai.provider.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.uoai.asr.audio.AudioDecoder
import com.uoai.core.common.DispatcherProvider
import com.uoai.inference.ModelCapabilities
import com.uoai.inference.MultimodalImageInput
import com.uoai.tts.audio.TtsAudioUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.min

/**
 * Processes chat file, image, audio, and Gemma 4 video attachments using native Android & existing
 * `:asr` / `:tts` / `:inference` pipelines while strictly enforcing model capabilities.
 */
@Singleton
class ChatAttachmentProcessor @Inject constructor(
    @ApplicationContext private val context: Context,
    private val audioDecoder: AudioDecoder,
    private val dispatchers: DispatcherProvider,
) {
    companion object {
        private const val MAX_DOCUMENT_CHARS = 24_000
        private const val MAX_TEXT_FILE_BYTES = 4L * 1024L * 1024L
        private const val MAX_IMAGE_DIM_PX = 1024
        private const val MAX_PDF_DIM_PX = 1280
        private const val MAX_VIDEO_FRAME_DIM_PX = 768
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif")
        private val AUDIO_EXTENSIONS = setOf("wav", "mp3", "m4a", "aac", "ogg", "opus", "flac", "webm", "amr", "3gp", "pcm")
        private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "mov", "webm", "3gp", "avi", "m4v")
    }

    private val attachmentsDir: File by lazy {
        File(context.filesDir, "chat_attachments").apply { mkdirs() }
    }

    fun inferKind(uri: Uri): ChatAttachmentKind {
        val name = resolveDisplayName(uri).lowercase()
        val mime = context.contentResolver.getType(uri)?.lowercase().orEmpty()
        val ext = name.substringAfterLast('.', "")
        return when {
            mime.startsWith("image/") || ext in IMAGE_EXTENSIONS -> ChatAttachmentKind.IMAGE
            mime.startsWith("video/") || ext in VIDEO_EXTENSIONS -> ChatAttachmentKind.VIDEO
            mime.startsWith("audio/") || ext in AUDIO_EXTENSIONS -> ChatAttachmentKind.AUDIO
            else -> ChatAttachmentKind.DOCUMENT
        }
    }

    suspend fun processDocument(
        uri: Uri,
        capabilities: ModelCapabilities,
        onProgress: (Float) -> Unit,
    ): ChatPendingAttachment = withContext(dispatchers.io) {
        onProgress(0.15f)
        val (name, size) = queryNameAndSize(uri)
        val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
        val id = UUID.randomUUID().toString()
        val ext = name.substringAfterLast('.', "txt").lowercase()
        val copied = copyUriToStorage(uri, id, name)
        onProgress(0.45f)

        val isPdf = mime == "application/pdf" || ext == "pdf"
        if (isPdf) {
            if (!capabilities.vision) {
                throw UnsupportedOperationException(
                    "PDF visual page reading requires a vision-capable model (e.g. Gemma 4 with Vision). Load a vision model or attach .txt, .md, .json, .csv, or source code files.",
                )
            }
            val maxPages = capabilities.maxVisionFrames.coerceIn(1, 4)
            val pages = renderPdfPages(copied, maxPages) { frac -> onProgress(0.45f + frac * 0.45f) }
            val thumbPath = pages.firstOrNull()?.let { saveThumb(id, it.bytes) }
            onProgress(1f)
            return@withContext ChatPendingAttachment(
                persisted = ChatPersistedAttachment(
                    id = id,
                    kind = ChatAttachmentKind.DOCUMENT,
                    displayName = name,
                    mimeType = mime,
                    sizeBytes = size.coerceAtLeast(copied.length()),
                    localPath = copied.absolutePath,
                    thumbnailPath = thumbPath,
                    summaryLine = "PDF · ${pages.size} rendered page(s) for vision inspection",
                ),
                isProcessing = false,
                progress = 1f,
                imageInputs = pages,
            )
        }

        if (copied.length() > MAX_TEXT_FILE_BYTES) {
            throw IllegalArgumentException("Document exceeds 4 MB text limit ($name).")
        }
        val bytes = copied.readBytes()
        val checkLen = min(bytes.size, 4096)
        val nulCount = (0 until checkLen).count { bytes[it].toInt() == 0 }
        if (nulCount > 4) {
            throw UnsupportedOperationException("Binary file '$name' is not readable text/code.")
        }
        onProgress(0.75f)
        val rawText = bytes.toString(Charsets.UTF_8).replace("\r\n", "\n")
        val truncated = rawText.length > MAX_DOCUMENT_CHARS
        val docText = if (truncated) rawText.take(MAX_DOCUMENT_CHARS) else rawText
        val lineCount = rawText.count { it == '\n' } + 1
        onProgress(1f)
        ChatPendingAttachment(
            persisted = ChatPersistedAttachment(
                id = id,
                kind = ChatAttachmentKind.DOCUMENT,
                displayName = name,
                mimeType = mime,
                sizeBytes = size.coerceAtLeast(copied.length()),
                localPath = copied.absolutePath,
                extractedCharCount = docText.length,
                summaryLine = buildString {
                    append("$lineCount lines · ${docText.length} chars")
                    if (truncated) append(" (trimmed from ${rawText.length})")
                },
            ),
            isProcessing = false,
            progress = 1f,
            extractedDocumentText = docText,
        )
    }

    suspend fun processImage(
        uri: Uri,
        capabilities: ModelCapabilities,
        onProgress: (Float) -> Unit,
    ): ChatPendingAttachment = withContext(dispatchers.io) {
        if (!capabilities.vision) {
            throw UnsupportedOperationException(
                capabilities.visionUnsupportedReason
                    ?: "The active LLM does not support image analysis. Switch to a vision-capable model (e.g. Gemma 4).",
            )
        }
        onProgress(0.2f)
        val (name, size) = queryNameAndSize(uri)
        val mime = context.contentResolver.getType(uri) ?: "image/jpeg"
        val id = UUID.randomUUID().toString()
        val copied = copyUriToStorage(uri, id, name)
        onProgress(0.55f)

        val decoded = decodeOrientedBitmap(copied, MAX_IMAGE_DIM_PX)
            ?: throw IllegalArgumentException("Could not decode image '$name'.")
        val jpegBytes = bitmapToJpeg(decoded, quality = 88)
        val w = decoded.width
        val h = decoded.height
        val thumbPath = saveThumb(id, jpegBytes)
        decoded.recycle()
        onProgress(1f)

        ChatPendingAttachment(
            persisted = ChatPersistedAttachment(
                id = id,
                kind = ChatAttachmentKind.IMAGE,
                displayName = name,
                mimeType = mime,
                sizeBytes = size.coerceAtLeast(copied.length()),
                localPath = copied.absolutePath,
                thumbnailPath = thumbPath,
                widthPx = w,
                heightPx = h,
                summaryLine = "${w}×${h} image ready",
            ),
            isProcessing = false,
            progress = 1f,
            imageInputs = listOf(MultimodalImageInput(jpegBytes, label = "[Image: $name]")),
        )
    }

    suspend fun processAudioFile(
        uri: Uri,
        capabilities: ModelCapabilities,
        onProgress: (Float) -> Unit,
    ): ChatPendingAttachment = withContext(dispatchers.io) {
        onProgress(0.15f)
        val (name, size) = queryNameAndSize(uri)
        val mime = context.contentResolver.getType(uri) ?: "audio/wav"
        val id = UUID.randomUUID().toString()
        val copied = copyUriToStorage(uri, id, name)
        onProgress(0.45f)

        val decoded = audioDecoder.decode(
            file = copied,
            contentType = mime,
            fileName = name,
            maxDurationSec = 180,
        )
        val durMs = (decoded.samples.size.toLong() * 1000L) / decoded.sampleRate.coerceAtLeast(8_000)
        onProgress(0.75f)
        val wavBytes = if (capabilities.audio) {
            TtsAudioUtils.encodeWavPcm16(decoded.samples, decoded.sampleRate)
        } else {
            null
        }
        onProgress(1f)

        ChatPendingAttachment(
            persisted = ChatPersistedAttachment(
                id = id,
                kind = ChatAttachmentKind.AUDIO,
                displayName = name,
                mimeType = mime,
                sizeBytes = size.coerceAtLeast(copied.length()),
                localPath = copied.absolutePath,
                durationMs = durMs,
                summaryLine = buildString {
                    append(formatDurationMs(durMs))
                    append(" · ")
                    append(if (capabilities.audio) "Direct LLM audio ready (or transcribe)" else "Transcribe via ASR before sending")
                },
            ),
            isProcessing = false,
            progress = 1f,
            audioWavBytes = wavBytes,
            audioPcm16k = decoded.samples,
        )
    }

    suspend fun processVideo(
        uri: Uri,
        capabilities: ModelCapabilities,
        onProgress: (Float) -> Unit,
    ): ChatPendingAttachment = withContext(dispatchers.io) {
        if (!capabilities.video) {
            throw UnsupportedOperationException(
                capabilities.videoUnsupportedReason
                    ?: "Video understanding is enabled only for compatible Gemma 4 models with verified native video and vision capabilities.",
            )
        }
        onProgress(0.1f)
        val (name, size) = queryNameAndSize(uri)
        val mime = context.contentResolver.getType(uri) ?: "video/mp4"
        val id = UUID.randomUUID().toString()
        val copied = copyUriToStorage(uri, id, name)
        onProgress(0.25f)

        val retriever = MediaMetadataRetriever()
        val frames = mutableListOf<MultimodalImageInput>()
        val timestampsSec = mutableListOf<Double>()
        var thumbPath: String? = null
        var durationMs = 0L
        var widthPx = 0
        var heightPx = 0

        try {
            retriever.setDataSource(copied.absolutePath)
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            widthPx = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            heightPx = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0

            val targetCount = capabilities.maxVisionFrames.coerceIn(2, 6)
            val safeDurMs = durationMs.coerceAtLeast(1_000L)
            for (idx in 0 until targetCount) {
                val frac = if (targetCount == 1) 0.5 else 0.06 + (0.88 * idx / (targetCount - 1).toDouble())
                val timeMs = (safeDurMs * frac).toLong()
                val rawBmp = retriever.getFrameAtTime(timeMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                if (rawBmp != null) {
                    val scaled = scaleBitmap(rawBmp, MAX_VIDEO_FRAME_DIM_PX)
                    val jpeg = bitmapToJpeg(scaled, quality = 82)
                    if (thumbPath == null) {
                        thumbPath = saveThumb(id, jpeg)
                    }
                    if (scaled !== rawBmp) scaled.recycle()
                    rawBmp.recycle()

                    val sec = timeMs / 1000.0
                    timestampsSec += sec
                    val label = "[Video Frame ${frames.size + 1} @ ${formatTimestampSec(sec)}]"
                    frames += MultimodalImageInput(jpeg, label = label)
                }
                onProgress(0.25f + 0.65f * ((idx + 1).toFloat() / targetCount))
            }
        } finally {
            runCatching { retriever.release() }
        }

        if (frames.isEmpty()) {
            throw IllegalArgumentException("Could not decode any video frames from '$name'.")
        }

        onProgress(1f)
        ChatPendingAttachment(
            persisted = ChatPersistedAttachment(
                id = id,
                kind = ChatAttachmentKind.VIDEO,
                displayName = name,
                mimeType = mime,
                sizeBytes = size.coerceAtLeast(copied.length()),
                localPath = copied.absolutePath,
                thumbnailPath = thumbPath,
                durationMs = durationMs,
                widthPx = widthPx.takeIf { it > 0 },
                heightPx = heightPx.takeIf { it > 0 },
                frameTimestampsSec = timestampsSec,
                summaryLine = "Video ${formatDurationMs(durationMs)} · ${frames.size} sampled frames (${timestampsSec.joinToString(", ") { formatTimestampSec(it) }})",
            ),
            isProcessing = false,
            progress = 1f,
            imageInputs = frames,
        )
    }

    fun deleteAttachmentFiles(attachments: List<ChatPersistedAttachment>) {
        attachments.forEach { att ->
            runCatching { if (att.localPath.isNotBlank()) File(att.localPath).delete() }
            runCatching { att.thumbnailPath?.let { File(it).delete() } }
        }
    }

    private fun renderPdfPages(pdfFile: File, maxPages: Int, onProgress: (Float) -> Unit): List<MultimodalImageInput> {
        val pfd = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = PdfRenderer(pfd)
        val out = mutableListOf<MultimodalImageInput>()
        try {
            val total = renderer.pageCount
            val renderCount = min(total, maxPages)
            for (i in 0 until renderCount) {
                renderer.openPage(i).use { page ->
                    val scale = MAX_PDF_DIM_PX.toFloat() / max(page.width, page.height).coerceAtLeast(1)
                    val w = (page.width * min(scale, 2.0f)).toInt().coerceAtLeast(1)
                    val h = (page.height * min(scale, 2.0f)).toInt().coerceAtLeast(1)
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bmp)
                    canvas.drawColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val jpeg = bitmapToJpeg(bmp, quality = 84)
                    bmp.recycle()
                    out += MultimodalImageInput(jpeg, label = "[Document ${pdfFile.name} · Page ${i + 1} of $total]")
                }
                onProgress((i + 1).toFloat() / renderCount.coerceAtLeast(1))
            }
        } finally {
            runCatching { renderer.close() }
            runCatching { pfd.close() }
        }
        return out
    }

    private fun copyUriToStorage(uri: Uri, id: String, displayName: String): File {
        val safeName = displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val dest = File(attachmentsDir, "${id}_$safeName")
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Could not read selected file: $displayName")
        input.use { src ->
            FileOutputStream(dest).use { out -> src.copyTo(out) }
        }
        return dest
    }

    private fun saveThumb(id: String, jpegBytes: ByteArray): String {
        val file = File(attachmentsDir, "${id}_thumb.jpg")
        file.writeBytes(jpegBytes)
        return file.absolutePath
    }

    private fun queryNameAndSize(uri: Uri): Pair<String, Long> {
        var name: String? = null
        var size = 0L
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIdx >= 0) name = c.getString(nameIdx)
                val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIdx >= 0) size = c.getLong(sizeIdx)
            }
        }
        val cleanName = name?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "attachment"
        return cleanName to size
    }

    private fun resolveDisplayName(uri: Uri): String = queryNameAndSize(uri).first

    private fun decodeOrientedBitmap(file: File, maxDim: Int): Bitmap? {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
        val rawMax = max(boundsOpts.outWidth, boundsOpts.outHeight)
        var sample = 1
        while (rawMax / sample > maxDim * 2) sample *= 2
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null

        val orientation = runCatching {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
        }
        val oriented = if (!matrix.isIdentity) {
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true).also { raw.recycle() }
        } else {
            raw
        }
        val scaled = scaleBitmap(oriented, maxDim)
        if (scaled !== oriented) oriented.recycle()
        return scaled
    }

    private fun scaleBitmap(src: Bitmap, maxDim: Int): Bitmap {
        val maxSide = max(src.width, src.height)
        if (maxSide <= maxDim) return src
        val ratio = maxDim.toFloat() / maxSide.toFloat()
        val w = (src.width * ratio).toInt().coerceAtLeast(1)
        val h = (src.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, w, h, true)
    }

    private fun bitmapToJpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, baos)
        return baos.toByteArray()
    }

    private fun formatDurationMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val m = totalSec / 60L
        val s = totalSec % 60L
        return String.format(Locale.US, "%d:%02d", m, s)
    }

    private fun formatTimestampSec(sec: Double): String {
        val m = (sec / 60.0).toInt()
        val s = sec - m * 60.0
        return String.format(Locale.US, "%02d:%04.1f", m, s)
    }
}

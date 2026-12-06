package com.uoai.tts.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

data class RecordedVoiceClip(
    val samples: FloatArray,
    val sampleRateHz: Int,
    val durationMs: Long,
)

/**
 * Captures mono PCM-16 audio from the device microphone cleanly at 24 kHz (PocketTTS native rate),
 * falling back to 16 kHz if the hardware HAL does not support 24 kHz capture.
 */
class TtsVoiceRecorder {
    private val active = AtomicBoolean(false)

    val isRecording: Boolean get() = active.get()

    @SuppressLint("MissingPermission")
    suspend fun recordUntilStopped(
        maxDurationMs: Long = 60_000L,
        onLevelAndDuration: (rmsLevel: Float, durationMs: Long) -> Unit = { _, _ -> },
    ): RecordedVoiceClip = withContext(Dispatchers.IO) {
        check(active.compareAndSet(false, true)) { "Microphone recording is already in progress" }
        var recorder: AudioRecord? = null
        try {
            val (rec, sampleRate) = createRecorder()
            recorder = rec
            val chunkShorts = (sampleRate / 20).coerceAtLeast(512) // ~50 ms read frames
            val buffer = ShortArray(chunkShorts)
            val collected = mutableListOf<FloatArray>()
            var totalSamples = 0L

            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("AudioRecord did not enter RECORDSTATE_RECORDING")
            }

            while (active.get()) {
                currentCoroutineContext().ensureActive()
                val readCount = rec.read(buffer, 0, buffer.size)
                if (readCount > 0) {
                    val floats = FloatArray(readCount)
                    var sumSq = 0.0
                    for (i in 0 until readCount) {
                        val f = buffer[i] / 32768f
                        floats[i] = f
                        sumSq += (f * f).toDouble()
                    }
                    collected += floats
                    totalSamples += readCount
                    val rms = sqrt(sumSq / readCount).toFloat()
                    val level = (rms * 4.5f).coerceIn(0f, 1f)
                    val durationMs = (totalSamples * 1000L) / sampleRate
                    onLevelAndDuration(level, durationMs)
                    if (durationMs >= maxDurationMs) {
                        active.set(false)
                        break
                    }
                } else if (readCount < 0) {
                    throw IllegalStateException("Microphone read failed (code $readCount)")
                }
            }

            val merged = TtsAudioUtils.mergeChunks(collected)
            val durationMs = if (merged.isEmpty()) 0L else (merged.size.toLong() * 1000L) / sampleRate
            RecordedVoiceClip(
                samples = merged,
                sampleRateHz = sampleRate,
                durationMs = durationMs,
            )
        } finally {
            active.set(false)
            runCatching {
                recorder?.let { r ->
                    if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        r.stop()
                    }
                    r.release()
                }
            }
        }
    }

    fun stop() {
        active.set(false)
    }

    @SuppressLint("MissingPermission")
    private fun createRecorder(): Pair<AudioRecord, Int> {
        val candidates = intArrayOf(24_000, 16_000)
        var lastError = "Device rejected mono PCM-16 microphone configuration"
        for (sr in candidates) {
            val minBuf = AudioRecord.getMinBufferSize(
                sr,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) continue
            val bufBytes = maxOf(minBuf * 2, (sr / 5) * 2)
            val rec = try {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sr,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes,
                )
            } catch (sec: SecurityException) {
                throw sec
            } catch (e: Exception) {
                lastError = e.message ?: lastError
                continue
            }
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                return rec to sr
            }
            rec.release()
        }
        throw IllegalStateException(lastError)
    }
}

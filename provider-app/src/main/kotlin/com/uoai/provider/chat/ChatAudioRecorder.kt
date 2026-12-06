package com.uoai.provider.chat

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.uoai.tts.audio.TtsAudioUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.sqrt

data class RecordedAudioCapture(
    val pcm16kMono: FloatArray,
    val wavBytes: ByteArray,
    val sampleRateHz: Int,
    val durationMs: Long,
)

/**
 * Pause-and-resume capable 16 kHz mono PCM16 microphone recorder for in-chat voice input.
 * Pauses hardware capture cleanly during [pause] so no dead air accumulates before [resume].
 */
@Singleton
class ChatAudioRecorder @Inject constructor() {
    companion object {
        const val SAMPLE_RATE = 16_000
        private const val MAX_SECONDS = 120
    }

    private val lock = Any()
    private val chunks = mutableListOf<FloatArray>()
    private var totalSamples = 0
    private val isActive = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private var recordJob: Job? = null

    private val _amplitude = MutableStateFlow(0f)
    val amplitude: StateFlow<Float> = _amplitude.asStateFlow()

    private val _elapsedMs = MutableStateFlow(0L)
    val elapsedMs: StateFlow<Long> = _elapsedMs.asStateFlow()

    @SuppressLint("MissingPermission")
    fun start(
        scope: CoroutineScope,
        keepFullCapture: Boolean = true,
        onFrame: ((FloatArray) -> Unit)? = null,
        onMaxDurationReached: (RecordedAudioCapture?) -> Unit = {},
        onError: (String) -> Unit,
    ): Boolean {
        if (isActive.get()) return false
        synchronized(lock) {
            chunks.clear()
            totalSamples = 0
        }
        _amplitude.value = 0f
        _elapsedMs.value = 0L
        isPaused.set(false)

        val testRec = createAudioRecord(onError) ?: return false
        testRec.release()

        isActive.set(true)
        recordJob = scope.launch(Dispatchers.IO) {
            var recorder: AudioRecord? = null
            val shortBuf = ShortArray(1600) // 100 ms blocks
            val maxSamples = MAX_SECONDS * SAMPLE_RATE
            try {
                while (isActive.get()) {
                    if (isPaused.get()) {
                        if (recorder != null) {
                            runCatching { recorder.stop() }
                            runCatching { recorder.release() }
                            recorder = null
                        }
                        _amplitude.value = 0f
                        delay(40L)
                        continue
                    }

                    if (recorder == null) {
                        recorder = createAudioRecord(onError)
                        if (recorder == null) {
                            isActive.set(false)
                            break
                        }
                        recorder.startRecording()
                    }

                    val read = recorder.read(shortBuf, 0, shortBuf.size)
                    if (read > 0) {
                        var sumSq = 0.0
                        val floats = FloatArray(read) { i ->
                            val f = shortBuf[i] / 32768f
                            sumSq += f * f
                            f
                        }
                        val rms = sqrt(sumSq / read).toFloat()
                        _amplitude.value = (rms * 5.0f).coerceIn(0.03f, 1f)
                        val newTotal: Int
                        synchronized(lock) {
                            if (keepFullCapture) {
                                chunks += floats
                            }
                            totalSamples += read
                            newTotal = totalSamples
                        }
                        _elapsedMs.value = (newTotal.toLong() * 1000L) / SAMPLE_RATE
                        onFrame?.invoke(floats)
                        if (newTotal >= maxSamples) {
                            isActive.set(false)
                            runCatching { recorder.stop() }
                            runCatching { recorder.release() }
                            recorder = null
                            onMaxDurationReached(if (keepFullCapture) buildCaptureLocked() else null)
                            break
                        }
                    } else if (read < 0) {
                        onError("Microphone read failed (code $read)")
                        isActive.set(false)
                        break
                    }
                }
            } catch (e: Throwable) {
                onError("Audio recording failed: ${e.message}")
            } finally {
                isActive.set(false)
                _amplitude.value = 0f
                if (recorder != null) {
                    runCatching { recorder.stop() }
                    runCatching { recorder.release() }
                }
            }
        }
        return true
    }

    fun pause() {
        if (isActive.get()) {
            isPaused.set(true)
            _amplitude.value = 0f
        }
    }

    fun resume() {
        if (isActive.get()) {
            isPaused.set(false)
        }
    }

    suspend fun stop(): RecordedAudioCapture? {
        isActive.set(false)
        isPaused.set(false)
        recordJob?.join()
        recordJob = null
        return buildCaptureLocked()
    }

    fun cancel() {
        isActive.set(false)
        isPaused.set(false)
        recordJob?.cancel()
        recordJob = null
        synchronized(lock) {
            chunks.clear()
            totalSamples = 0
        }
        _amplitude.value = 0f
        _elapsedMs.value = 0L
    }

    private fun buildCaptureLocked(): RecordedAudioCapture? {
        val merged: FloatArray
        synchronized(lock) {
            if (chunks.isEmpty() || totalSamples <= 0) return null
            merged = FloatArray(totalSamples)
            var off = 0
            for (c in chunks) {
                c.copyInto(merged, off)
                off += c.size
            }
        }
        val durationMs = (merged.size.toLong() * 1000L) / SAMPLE_RATE
        val wav = TtsAudioUtils.encodeWavPcm16(merged, SAMPLE_RATE)
        return RecordedAudioCapture(
            pcm16kMono = merged,
            wavBytes = wav,
            sampleRateHz = SAMPLE_RATE,
            durationMs = durationMs,
        )
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(onError: (String) -> Unit): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            onError("Device does not support 16 kHz mono microphone recording.")
            return null
        }
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, SAMPLE_RATE / 4 * 2),
            )
        } catch (se: SecurityException) {
            onError("Microphone permission denied: ${se.message}")
            return null
        } catch (e: Exception) {
            onError("Could not start microphone: ${e.message}")
            return null
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            onError("Microphone hardware failed to initialize.")
            return null
        }
        return rec
    }
}

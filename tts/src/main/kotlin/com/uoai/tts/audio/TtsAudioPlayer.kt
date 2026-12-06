package com.uoai.tts.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Observable playback progress state supporting play, pause, resume, and stop in chat & settings UIs.
 */
data class TtsPlaybackState(
    val activeId: String? = null,
    val isPlaying: Boolean = false,
    val isPaused: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
) {
    val progress: Float
        get() = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
}

/**
 * Real-time Android `AudioTrack` PCM player supporting incremental chunk streaming during generation,
 * pause/resume & progress tracking, full waveform replay without trimming buffered tails, and asset previews.
 */
class TtsAudioPlayer {
    private val lock = Any()
    private var track: AudioTrack? = null
    private var mediaPlayer: MediaPlayer? = null
    private var activeSampleRate: Int = 0
    private val playingFlag = AtomicBoolean(false)
    private val pausedFlag = AtomicBoolean(false)
    private val writtenFrames = AtomicLong(0L)
    @Volatile private var activePlaybackId: String? = null
    @Volatile private var expectedDurationMs: Long = 0L

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _playbackState = MutableStateFlow(TtsPlaybackState())
    val playbackState: StateFlow<TtsPlaybackState> = _playbackState.asStateFlow()

    private val _playingSamplePath = MutableStateFlow<String?>(null)
    val playingSamplePath: StateFlow<String?> = _playingSamplePath.asStateFlow()

    fun beginStream(sampleRateHz: Int, playbackId: String? = null, totalDurationMs: Long = 0L) {
        synchronized(lock) {
            stopLocked()
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRateHz,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_FLOAT,
            ).coerceAtLeast(sampleRateHz / 2 * 4)
            val audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(sampleRateHz)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track = audioTrack
            activeSampleRate = sampleRateHz
            activePlaybackId = playbackId
            expectedDurationMs = totalDurationMs
            writtenFrames.set(0L)
            pausedFlag.set(false)
            playingFlag.set(true)
            _isPlaying.value = true
            _playbackState.value = TtsPlaybackState(
                activeId = playbackId,
                isPlaying = true,
                isPaused = false,
                positionMs = 0L,
                durationMs = totalDurationMs,
            )
            audioTrack.play()
        }
    }

    fun writeChunk(samples: FloatArray) {
        if (!playingFlag.get() || samples.isEmpty()) return
        val current = synchronized(lock) { track } ?: return
        writeAllSamples(current, samples)
        updatePlaybackProgress(current)
    }

    private fun writeAllSamples(audioTrack: AudioTrack, samples: FloatArray) {
        var offset = 0
        while (playingFlag.get() && offset < samples.size) {
            if (pausedFlag.get()) {
                updatePlaybackProgress(audioTrack)
                runCatching { Thread.sleep(25L) }
                continue
            }
            val written = runCatching {
                audioTrack.write(samples, offset, samples.size - offset, AudioTrack.WRITE_BLOCKING)
            }.getOrDefault(-1)
            if (written <= 0) break
            offset += written
            writtenFrames.addAndGet(written.toLong())
            updatePlaybackProgress(audioTrack)
        }
    }

    private fun updatePlaybackProgress(audioTrack: AudioTrack) {
        val id = activePlaybackId ?: return
        val rate = activeSampleRate.takeIf { it > 0 } ?: 22_050
        val head = (audioTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL)
        val posMs = (head * 1000L) / rate
        val dur = expectedDurationMs.takeIf { it > 0L } ?: ((writtenFrames.get() * 1000L) / rate)
        val paused = pausedFlag.get()
        val playing = playingFlag.get() && !paused
        _playbackState.value = TtsPlaybackState(
            activeId = id,
            isPlaying = playing,
            isPaused = paused,
            positionMs = if (dur > 0L) posMs.coerceAtMost(dur) else posMs,
            durationMs = dur,
        )
    }

    fun pause() {
        synchronized(lock) {
            val current = track ?: return
            if (!playingFlag.get() || pausedFlag.get()) return
            pausedFlag.set(true)
            runCatching { current.pause() }
            _isPlaying.value = false
            updatePlaybackProgress(current)
        }
    }

    fun resume() {
        synchronized(lock) {
            val current = track ?: return
            if (!playingFlag.get() || !pausedFlag.get()) return
            pausedFlag.set(false)
            runCatching { current.play() }
            _isPlaying.value = true
            updatePlaybackProgress(current)
        }
    }

    /**
     * Drains all buffered PCM frames through the Android audio mixer before releasing [AudioTrack],
     * keeping [AudioTrack.PLAYSTATE_PLAYING] active throughout drain because calling [AudioTrack.stop]
     * early on MODE_STREAM resets [AudioTrack.getPlaybackHeadPosition] to 0 on Android 14 devices.
     */
    fun finishStream() {
        val current: AudioTrack
        val sampleRate: Int
        synchronized(lock) {
            current = track ?: return
            sampleRate = activeSampleRate.takeIf { it > 0 } ?: 22_050
        }

        try {
            val speechFrames = writtenFrames.get()
            val headBeforePad = (current.playbackHeadPosition.toLong() and 0xFFFFFFFFL)
            if (playingFlag.get()) {
                // Append 450 ms of zero-amplitude tail so AudioFlinger + HAL/DSP/BT pipelines flush every spoken frame.
                val padFrames = TtsAudioDrainMath.padFrameCount(sampleRate)
                writeAllSamples(current, FloatArray(padFrames))
            }

            val totalFrames = writtenFrames.get()
            if (playingFlag.get() && totalFrames > 0L) {
                val bounds = TtsAudioDrainMath.computeBounds(
                    speechFrames = speechFrames,
                    totalFramesWithPad = totalFrames,
                    headBeforePad = headBeforePad,
                    sampleRateHz = sampleRate,
                )
                var activeElapsedMs = 0L
                var lastTickMs = SystemClock.elapsedRealtime()

                while (playingFlag.get()) {
                    val now = SystemClock.elapsedRealtime()
                    val delta = (now - lastTickMs).coerceAtLeast(0L)
                    lastTickMs = now
                    if (pausedFlag.get()) {
                        updatePlaybackProgress(current)
                        runCatching { Thread.sleep(25L) }
                        continue
                    }
                    activeElapsedMs += delta
                    updatePlaybackProgress(current)
                    val head = (current.playbackHeadPosition.toLong() and 0xFFFFFFFFL)
                    if (head >= totalFrames && activeElapsedMs >= bounds.minSpeechRemainingMs) {
                        break
                    }
                    if (activeElapsedMs >= bounds.maxWaitMs) {
                        break
                    }
                    if (current.playState != AudioTrack.PLAYSTATE_PLAYING && activeElapsedMs >= bounds.minTotalRemainingMs) {
                        break
                    }
                    try {
                        Thread.sleep(15L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        } finally {
            synchronized(lock) {
                if (track === current) {
                    track = null
                    playingFlag.set(false)
                    pausedFlag.set(false)
                    activePlaybackId = null
                    expectedDurationMs = 0L
                    _isPlaying.value = false
                    _playbackState.value = TtsPlaybackState()
                }
            }
            runCatching {
                if (current.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    current.pause()
                    current.flush()
                    current.stop()
                }
                current.release()
            }
        }
    }

    fun playAll(samples: FloatArray, sampleRateHz: Int) =
        playClip(playbackId = null, samples = samples, sampleRateHz = sampleRateHz)

    fun playClip(playbackId: String?, samples: FloatArray, sampleRateHz: Int) {
        if (samples.isEmpty()) return
        val durMs = (samples.size.toLong() * 1000L) / sampleRateHz.coerceAtLeast(8_000)
        beginStream(sampleRateHz, playbackId = playbackId, totalDurationMs = durMs)
        try {
            var offset = 0
            val block = (sampleRateHz / 12).coerceAtLeast(1024)
            while (playingFlag.get() && offset < samples.size) {
                if (pausedFlag.get()) {
                    synchronized(lock) { track }?.let(::updatePlaybackProgress)
                    runCatching { Thread.sleep(25L) }
                    continue
                }
                val end = minOf(offset + block, samples.size)
                writeChunk(samples.copyOfRange(offset, end))
                offset = end
            }
        } finally {
            finishStream()
        }
    }

    fun playAssetSample(
        context: Context,
        assetPath: String,
        onError: (String) -> Unit = {},
    ) {
        if (assetPath.isBlank()) {
            onError("No voice sample attached.")
            return
        }
        synchronized(lock) {
            stopLocked()
            val player = MediaPlayer()
            try {
                player.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                runCatching {
                    context.assets.openFd(assetPath).use { afd ->
                        player.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                    }
                }.getOrElse {
                    val cached = File(context.cacheDir, "tts_preview_${assetPath.substringAfterLast('/')}")
                    context.assets.open(assetPath).use { input ->
                        cached.outputStream().use { out -> input.copyTo(out) }
                    }
                    player.setDataSource(cached.absolutePath)
                }
                player.setOnCompletionListener { mp ->
                    synchronized(lock) {
                        if (mediaPlayer === mp) {
                            mediaPlayer = null
                            playingFlag.set(false)
                            _isPlaying.value = false
                            _playingSamplePath.value = null
                        }
                    }
                    runCatching { mp.release() }
                }
                player.setOnErrorListener { mp, what, extra ->
                    synchronized(lock) {
                        if (mediaPlayer === mp) {
                            mediaPlayer = null
                            playingFlag.set(false)
                            _isPlaying.value = false
                            _playingSamplePath.value = null
                        }
                    }
                    runCatching { mp.release() }
                    onError("Sample playback failed (code $what/$extra)")
                    true
                }
                player.prepare()
                mediaPlayer = player
                playingFlag.set(true)
                _isPlaying.value = true
                _playingSamplePath.value = assetPath
                player.start()
            } catch (e: Exception) {
                runCatching { player.release() }
                mediaPlayer = null
                playingFlag.set(false)
                _isPlaying.value = false
                _playingSamplePath.value = null
                onError("Could not play voice sample: ${e.message}")
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        playingFlag.set(false)
        pausedFlag.set(false)
        activePlaybackId = null
        expectedDurationMs = 0L
        _isPlaying.value = false
        _playbackState.value = TtsPlaybackState()
        _playingSamplePath.value = null
        val t = track
        track = null
        if (t != null) {
            runCatching {
                t.pause()
                t.flush()
                t.stop()
                t.release()
            }
        }
        val mp = mediaPlayer
        mediaPlayer = null
        if (mp != null) {
            runCatching {
                if (mp.isPlaying) mp.stop()
                mp.release()
            }
        }
    }
}

internal data class TtsDrainBounds(
    val minSpeechRemainingMs: Long,
    val minTotalRemainingMs: Long,
    val maxWaitMs: Long,
)

internal object TtsAudioDrainMath {
    private const val TAIL_SILENCE_SECONDS = 0.45f

    fun padFrameCount(sampleRateHz: Int): Int {
        val safeRate = sampleRateHz.coerceAtLeast(8_000)
        return (safeRate * TAIL_SILENCE_SECONDS).toInt().coerceAtLeast(1)
    }

    fun computeBounds(
        speechFrames: Long,
        totalFramesWithPad: Long,
        headBeforePad: Long,
        sampleRateHz: Int,
    ): TtsDrainBounds {
        val safeRate = sampleRateHz.coerceAtLeast(8_000).toLong()
        val unplayedSpeechFrames = (speechFrames - headBeforePad).coerceAtLeast(0L)
        val unplayedTotalFrames = (totalFramesWithPad - headBeforePad).coerceAtLeast(0L)
        val minSpeechMs = (unplayedSpeechFrames * 1000L) / safeRate
        val minTotalMs = (unplayedTotalFrames * 1000L) / safeRate
        val maxWaitMs = (minTotalMs + 1_500L).coerceIn(500L, 15_000L)
        return TtsDrainBounds(
            minSpeechRemainingMs = minSpeechMs,
            minTotalRemainingMs = minTotalMs,
            maxWaitMs = maxWaitMs,
        )
    }
}

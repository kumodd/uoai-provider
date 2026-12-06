package com.uoai.tts.audio

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

@Serializable
enum class TtsAudioFormat(
    val apiId: String,
    val label: String,
    val contentType: String,
    val extension: String,
) {
    @SerialName("wav") WAV("wav", "WAV (PCM 16-bit)", "audio/wav", "wav"),
    @SerialName("pcm") PCM_S16LE("pcm", "Raw PCM s16le", "audio/pcm", "pcm"),
    @SerialName("f32le") FLOAT32_LE("f32le", "PCM Float32 LE", "application/octet-stream", "f32"),
    ;

    companion object {
        fun parseOrNull(raw: String?): TtsAudioFormat? =
            entries.firstOrNull { it.apiId.equals(raw?.trim(), ignoreCase = true) }
    }
}

@Serializable
enum class TtsSampleRateOption(val sampleRateHz: Int?, val label: String) {
    @SerialName("native") NATIVE(null, "Native (Model)"),
    @SerialName("16000") HZ_16000(16_000, "16 kHz"),
    @SerialName("22050") HZ_22050(22_050, "22.05 kHz"),
    @SerialName("24000") HZ_24000(24_000, "24 kHz"),
    @SerialName("44100") HZ_44100(44_100, "44.1 kHz"),
    @SerialName("48000") HZ_48000(48_000, "48 kHz"),
    ;

    companion object {
        fun fromHz(hz: Int?): TtsSampleRateOption = when (hz) {
            null, 0 -> NATIVE
            16_000 -> HZ_16000
            22_050 -> HZ_22050
            24_000 -> HZ_24000
            44_100 -> HZ_44100
            48_000 -> HZ_48000
            else -> NATIVE
        }
    }
}

@Serializable
data class TtsAudioValidation(
    val valid: Boolean,
    val sampleCount: Int,
    val sampleRateHz: Int,
    val durationMs: Long,
    val rmsEnergy: Float,
    val peakAmplitude: Float,
    val hasNonFiniteSamples: Boolean,
    val issue: String? = null,
)

object TtsAudioUtils {
    fun resampleLinear(input: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        if (srcRate <= 0 || dstRate <= 0 || srcRate == dstRate || input.isEmpty()) return input
        val outLen = ((input.size.toLong() * dstRate) / srcRate).toInt().coerceAtLeast(1)
        val out = FloatArray(outLen)
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val lastIdx = input.size - 1
        for (i in 0 until outLen) {
            val pos = i * ratio
            val idx = pos.toInt()
            val frac = (pos - idx).toFloat()
            val a = input[idx.coerceAtMost(lastIdx)]
            val b = input[(idx + 1).coerceAtMost(lastIdx)]
            out[i] = a + (b - a) * frac
        }
        return out
    }

    fun encode(samples: FloatArray, sampleRateHz: Int, format: TtsAudioFormat): ByteArray = when (format) {
        TtsAudioFormat.WAV -> encodeWavPcm16(samples, sampleRateHz)
        TtsAudioFormat.PCM_S16LE -> encodePcm16Le(samples)
        TtsAudioFormat.FLOAT32_LE -> encodeFloat32Le(samples)
    }

    fun wavHeader(dataBytes: Long = -1L, sampleRateHz: Int, channels: Int = 1, bitsPerSample: Int = 16): ByteArray {
        val header = ByteArray(44)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val unknownLen = dataBytes < 0
        val riffSize = if (unknownLen) -1 else (36L + dataBytes).toInt()
        val dataSize = if (unknownLen) -1 else dataBytes.toInt()
        val byteRate = sampleRateHz * channels * (bitsPerSample / 8)
        val blockAlign = (channels * (bitsPerSample / 8)).toShort()

        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte(); header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        bb.putInt(4, riffSize)
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte(); header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte(); header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        bb.putInt(16, 16)
        bb.putShort(20, 1)
        bb.putShort(22, channels.toShort())
        bb.putInt(24, sampleRateHz)
        bb.putInt(28, byteRate)
        bb.putShort(32, blockAlign)
        bb.putShort(34, bitsPerSample.toShort())
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte(); header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        bb.putInt(40, dataSize)
        return header
    }

    fun encodeWavPcm16(samples: FloatArray, sampleRateHz: Int): ByteArray {
        val dataBytes = samples.size.toLong() * 2L
        val out = ByteArray(44 + samples.size * 2)
        wavHeader(dataBytes = dataBytes, sampleRateHz = sampleRateHz).copyInto(out)
        writePcm16Samples(samples, out, offset = 44)
        return out
    }

    fun encodePcm16Le(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        writePcm16Samples(samples, out, offset = 0)
        return out
    }

    fun encodeFloat32Le(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 4)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) bb.putFloat(s)
        return out
    }

    private fun writePcm16Samples(samples: FloatArray, dst: ByteArray, offset: Int) {
        var pos = offset
        for (s in samples) {
            val safe = if (s.isFinite()) s else 0f
            val clamped = (safe.coerceIn(-1f, 1f) * 32767f).toInt().coerceIn(-32768, 32767)
            dst[pos++] = (clamped and 0xFF).toByte()
            dst[pos++] = ((clamped shr 8) and 0xFF).toByte()
        }
    }

    fun validateAudio(samples: FloatArray, sampleRateHz: Int): TtsAudioValidation {
        if (sampleRateHz <= 0) {
            return TtsAudioValidation(false, samples.size, sampleRateHz, 0L, 0f, 0f, false, "Invalid sample rate: $sampleRateHz")
        }
        if (samples.isEmpty()) {
            return TtsAudioValidation(false, 0, sampleRateHz, 0L, 0f, 0f, false, "Generated waveform is empty")
        }
        var sumSq = 0.0
        var peak = 0f
        var nonFinite = false
        for (s in samples) {
            if (!s.isFinite()) {
                nonFinite = true
                continue
            }
            val a = kotlin.math.abs(s)
            if (a > peak) peak = a
            sumSq += (s * s).toDouble()
        }
        val rms = sqrt(sumSq / samples.size).toFloat()
        val durationMs = (samples.size.toLong() * 1000L) / sampleRateHz
        val issue = when {
            nonFinite -> "Audio contains NaN/Infinity samples"
            peak < 1e-4f -> "Generated waveform is silent (peak=$peak)"
            else -> null
        }
        return TtsAudioValidation(
            valid = issue == null,
            sampleCount = samples.size,
            sampleRateHz = sampleRateHz,
            durationMs = durationMs,
            rmsEnergy = rms,
            peakAmplitude = peak,
            hasNonFiniteSamples = nonFinite,
            issue = issue,
        )
    }

    fun mergeChunks(chunks: List<FloatArray>): FloatArray {
        val total = chunks.sumOf { it.size }
        if (total == 0) return FloatArray(0)
        val out = FloatArray(total)
        var pos = 0
        for (c in chunks) {
            c.copyInto(out, pos)
            pos += c.size
        }
        return out
    }

    /** Decodes mono/stereo PCM8/16/24/32 or IEEE-float RIFF/WAVE bytes into mono float32 samples + sample rate. */
    fun decodeWavBytes(wavBytes: ByteArray): Pair<FloatArray, Int> {
        require(wavBytes.size >= 44) { "Reference audio is too small to be a valid WAV file" }
        val riff = String(wavBytes, 0, 4, Charsets.US_ASCII)
        val wave = String(wavBytes, 8, 4, Charsets.US_ASCII)
        require(riff == "RIFF" && wave == "WAVE") { "Reference audio must be a RIFF/WAVE file" }

        val bb = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var channels = 1
        var sampleRate = 24_000
        var audioFormat = 1
        var bitsPerSample = 16
        var dataOffset = -1
        var dataSize = 0

        while (pos + 8 <= wavBytes.size) {
            val id = String(wavBytes, pos, 4, Charsets.US_ASCII)
            val chunkSize = bb.getInt(pos + 4).coerceAtLeast(0)
            val bodyStart = pos + 8
            when (id) {
                "fmt " -> if (bodyStart + 16 <= wavBytes.size) {
                    audioFormat = bb.getShort(bodyStart).toInt() and 0xFFFF
                    channels = (bb.getShort(bodyStart + 2).toInt() and 0xFFFF).coerceAtLeast(1)
                    sampleRate = bb.getInt(bodyStart + 4).coerceAtLeast(8000)
                    bitsPerSample = bb.getShort(bodyStart + 14).toInt() and 0xFFFF
                }
                "data" -> {
                    dataOffset = bodyStart
                    dataSize = minOf(chunkSize, wavBytes.size - bodyStart)
                    break
                }
            }
            pos = bodyStart + chunkSize + (chunkSize and 1)
        }

        require(dataOffset >= 0 && dataSize > 0) { "WAV file has no readable audio data chunk" }
        val bytesPerSample = (bitsPerSample / 8).coerceAtLeast(1)
        val frameSize = bytesPerSample * channels
        val frames = dataSize / frameSize
        val mono = FloatArray(frames)
        val isFloat = audioFormat == 3

        var cursor = dataOffset
        for (i in 0 until frames) {
            var acc = 0f
            for (ch in 0 until channels) {
                val sample = when (bitsPerSample) {
                    8 -> ((wavBytes[cursor].toInt() and 0xFF) - 128) / 128f
                    16 -> {
                        val lo = wavBytes[cursor].toInt() and 0xFF
                        val hi = wavBytes[cursor + 1].toInt()
                        ((hi shl 8) or lo) / 32768f
                    }
                    24 -> {
                        val b0 = wavBytes[cursor].toInt() and 0xFF
                        val b1 = wavBytes[cursor + 1].toInt() and 0xFF
                        val b2 = wavBytes[cursor + 2].toInt()
                        ((b2 shl 16) or (b1 shl 8) or b0) / 8_388_608f
                    }
                    32 -> {
                        val bits = bb.getInt(cursor)
                        if (isFloat) java.lang.Float.intBitsToFloat(bits) else bits / 2_147_483_648f
                    }
                    else -> throw IllegalArgumentException("Unsupported WAV bit depth: $bitsPerSample")
                }
                acc += sample
                cursor += bytesPerSample
            }
            mono[i] = acc / channels
        }
        return mono to sampleRate
    }

    fun decodeWavFile(file: File): Pair<FloatArray, Int> = decodeWavBytes(file.readBytes())

    fun concatWavChunks(chunks: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for (c in chunks) out.write(c)
        return out.toByteArray()
    }
}

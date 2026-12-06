package com.uoai.tts

import com.uoai.tts.audio.TtsAudioDrainMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsAudioDrainPolicyTest {
    @Test
    fun `padFrameCount appends 450ms tail across supported sample rates`() {
        assertEquals(9_922, TtsAudioDrainMath.padFrameCount(22_050))
        assertEquals(10_800, TtsAudioDrainMath.padFrameCount(24_000))
        assertEquals(3_600, TtsAudioDrainMath.padFrameCount(4_000)) // coerced to 8 kHz floor
    }

    @Test
    fun `computeBounds preserves unplayed speech floor when playback head is zero`() {
        val sampleRate = 22_050
        val speechFrames = 17_640L // 800 ms short clip fully inside ring buffer
        val padFrames = TtsAudioDrainMath.padFrameCount(sampleRate)
        val bounds = TtsAudioDrainMath.computeBounds(
            speechFrames = speechFrames,
            totalFramesWithPad = speechFrames + padFrames,
            headBeforePad = 0L,
            sampleRateHz = sampleRate,
        )
        assertEquals(800L, bounds.minSpeechRemainingMs)
        assertTrue(bounds.minTotalRemainingMs >= 1_240L)
        assertTrue(bounds.maxWaitMs >= bounds.minTotalRemainingMs)
    }

    @Test
    fun `computeBounds computes remaining buffer wait mid-utterance`() {
        val sampleRate = 24_000
        val speechFrames = 64_433L
        val padFrames = TtsAudioDrainMath.padFrameCount(sampleRate)
        val bounds = TtsAudioDrainMath.computeBounds(
            speechFrames = speechFrames,
            totalFramesWithPad = speechFrames + padFrames,
            headBeforePad = 40_960L,
            sampleRateHz = sampleRate,
        )
        assertEquals(978L, bounds.minSpeechRemainingMs)
        assertEquals(1_428L, bounds.minTotalRemainingMs)
        assertEquals(2_928L, bounds.maxWaitMs)
    }

    @Test
    fun `computeBounds clamps cleanly when head already past speech frames`() {
        val bounds = TtsAudioDrainMath.computeBounds(
            speechFrames = 22_050L,
            totalFramesWithPad = 22_050L + 9_922L,
            headBeforePad = 25_000L,
            sampleRateHz = 22_050,
        )
        assertEquals(0L, bounds.minSpeechRemainingMs)
        assertTrue(bounds.minTotalRemainingMs >= 300L)
        assertTrue(bounds.maxWaitMs >= 500L)
    }
}

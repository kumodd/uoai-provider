package com.uoai.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsSentenceSegmenterTest {
    @Test
    fun `splits multi-sentence 1 minute script into short natural segments`() {
        val longText = buildString {
            appendLine("Welcome to local AI! First, let's check how streaming audio works cleanly on your phone.")
            appendLine("Each sentence should start speaking within a second, without allocating huge monolithic ONNX tensors.")
            append("When responses include decimal numbers like 3.14 or v1.2, they must stay intact instead of splitting mid-number, ")
            append("while very long clauses that keep running past one hundred and forty characters still break cleanly at natural punctuation, ")
            append("so playback never pauses or runs out of native RAM.")
        }

        val segments = TtsSentenceSegmenter.split(longText, maxSegmentChars = 145, firstSegmentMaxChars = 75)
        assertTrue("Expected >= 4 segments, got ${segments.size}", segments.size >= 4)
        assertTrue(segments.first().length <= 75)
        assertTrue(segments.drop(1).all { it.length <= 150 })
        assertTrue(segments.any { it.contains("3.14") })
        assertTrue(segments.any { it.contains("v1.2") })
        assertEquals("Welcome to local AI!", segments.first())
    }

    @Test
    fun `drops punctuation-only and blank segments`() {
        val messy = """
            ---
            ...
            Hello there.
            ***
            •
            All done!
        """.trimIndent()

        val segments = TtsSentenceSegmenter.split(messy)
        assertEquals(listOf("Hello there.", "All done!"), segments)
    }

    @Test
    fun `returns empty list for whitespace input`() {
        assertEquals(emptyList<String>(), TtsSentenceSegmenter.split("   \n\t  "))
    }
}

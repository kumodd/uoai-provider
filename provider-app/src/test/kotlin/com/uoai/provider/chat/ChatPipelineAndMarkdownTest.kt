package com.uoai.provider.chat

import com.uoai.provider.presentation.markdownToSpeakableText
import com.uoai.provider.ui.components.humanStatusLabel
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatPipelineAndMarkdownTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun `markdownToSpeakableText cleans code fences links and formatting`() {
        val md = """
            # Overview
            Use **local AI** cleanly with [Docs](https://example.com).
            ```kotlin
            fun greet() = println("Hi")
            ```
            - Fast
            - Private
        """.trimIndent()

        val spoken = markdownToSpeakableText(md)
        assertFalse(spoken.contains("```"))
        assertFalse(spoken.contains("**"))
        assertFalse(spoken.contains("https://example.com"))
        assertTrue(spoken.contains("Overview"))
        assertTrue(spoken.contains("local AI"))
        assertTrue(spoken.contains("Docs"))
        assertTrue(spoken.contains("Fast"))
        assertTrue(spoken.contains("Code snippet omitted"))
        assertTrue(spoken.contains("\n"))
    }

    @Test
    fun `ChatPersistedAttachment round trips cleanly via kotlinx serialization`() {
        val list = listOf(
            ChatPersistedAttachment(
                id = "att-1",
                kind = ChatAttachmentKind.VIDEO,
                displayName = "clip.mp4",
                mimeType = "video/mp4",
                sizeBytes = 2_048_000L,
                durationMs = 12_500L,
                widthPx = 1280,
                heightPx = 720,
                frameTimestampsSec = listOf(0.8, 4.1, 8.2, 11.7),
                summaryLine = "Video 0:12 · 4 frames",
            ),
        )
        val encoded = json.encodeToString(list)
        val decoded = json.decodeFromString<List<ChatPersistedAttachment>>(encoded)
        assertEquals(list, decoded)
    }

    @Test
    fun `humanStatusLabel formats raw enum strings for users`() {
        assertEquals("Not installed", humanStatusLabel("NOT_INSTALLED"))
        assertEquals("Not installed", humanStatusLabel("UNINSTALLED"))
        assertEquals("Local Kotlin", humanStatusLabel("PREDEFINED_KOTLIN"))
        assertEquals("Stopped", humanStatusLabel("STOPPED"))
        assertEquals("Ready", humanStatusLabel("READY"))
    }
}

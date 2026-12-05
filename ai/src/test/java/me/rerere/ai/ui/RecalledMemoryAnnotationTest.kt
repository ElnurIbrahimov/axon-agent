package me.rerere.ai.ui

import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA round - pins the RecalledMemory annotation's wire format: it rides inside the
 * persisted UIMessage.annotations list, so it must round-trip and must not disturb the
 * existing citation annotations.
 */
class RecalledMemoryAnnotationTest {

    private val json = Json

    @Test
    fun `recalled memory annotation round-trips through UIMessage json`() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("hello")),
            annotations = listOf(
                UIMessageAnnotation.RecalledMemory(ids = listOf(1, 7), count = 2),
                UIMessageAnnotation.UrlCitation(title = "example", url = "https://example.com"),
            ),
        )
        val encoded = json.encodeToString(UIMessage.serializer(), message)
        assertTrue("discriminator present", encoded.contains("recalled_memory"))
        val decoded = json.decodeFromString(UIMessage.serializer(), encoded)
        val recalled = decoded.annotations.filterIsInstance<UIMessageAnnotation.RecalledMemory>()
        assertEquals(1, recalled.size)
        assertEquals(listOf(1, 7), recalled.first().ids)
        assertEquals(2, recalled.first().count)
        assertEquals(1, decoded.annotations.filterIsInstance<UIMessageAnnotation.UrlCitation>().size)
    }

    @Test
    fun `messages with only legacy annotations still round-trip`() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("hi")),
            annotations = listOf(
                UIMessageAnnotation.UrlCitation(title = "t", url = "https://x.example"),
            ),
        )
        val encoded = json.encodeToString(UIMessage.serializer(), message)
        val decoded = json.decodeFromString(UIMessage.serializer(), encoded)
        assertEquals(1, decoded.annotations.size)
        assertTrue(decoded.annotations.first() is UIMessageAnnotation.UrlCitation)
        assertTrue(decoded.annotations.none { it is UIMessageAnnotation.RecalledMemory })
    }
}

package me.rerere.ai.provider.providers.claude

import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessageAnnotation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-22 ten-lens L02-6 - Anthropic streams web-search citations as `citations_delta`
 * events. The decoder had no branch for them, so every citation a web-search turn paid for was
 * silently dropped and the answer rendered with no sources.
 */
class ClaudeStreamCitationsTest {

    private fun event(type: String, data: String) = SseEvent(event = type, data = data)

    private fun textStart(index: Int = 0) = event(
        "content_block_start",
        """{"type":"content_block_start","index":$index,"content_block":{"type":"text","text":""}}""",
    )

    @Test
    fun `a web-search citation delta becomes a url citation`() {
        val decoder = ClaudeStreamDecoder()
        decoder.accept(textStart())
        decoder.accept(
            event(
                "content_block_delta",
                """{"type":"content_block_delta","index":0,"delta":{"type":"citations_delta","citation":{"type":"web_search_result_location","url":"https://example.com/a","title":"Example A"}}}""",
            ),
        )
        val chunks = decoder.accept(
            event("message_stop", """{"type":"message_stop"}"""),
        ).chunks + decoder.onClosed()

        val annotations = chunks.filterIsInstance<StreamChunk.Annotations>()
        assertTrue("a citation must be delivered", annotations.isNotEmpty())
        val citation = annotations.first().annotations
            .filterIsInstance<UIMessageAnnotation.UrlCitation>()
            .single()
        assertEquals("https://example.com/a", citation.url)
        assertEquals("Example A", citation.title)
    }

    @Test
    fun `a citation without a url is ignored`() {
        val decoder = ClaudeStreamDecoder()
        decoder.accept(textStart())
        val chunks = decoder.accept(
            event(
                "content_block_delta",
                """{"type":"content_block_delta","index":0,"delta":{"type":"citations_delta","citation":{"type":"char_location","cited_text":"x"}}}""",
            ),
        ).chunks
        assertFalse(chunks.any { it is StreamChunk.Annotations })
    }

    @Test
    fun `the same url is cited once`() {
        val decoder = ClaudeStreamDecoder()
        decoder.accept(textStart())
        repeat(2) {
            decoder.accept(
                event(
                    "content_block_delta",
                    """{"type":"content_block_delta","index":0,"delta":{"type":"citations_delta","citation":{"type":"web_search_result_location","url":"https://example.com/a","title":"A"}}}""",
                ),
            )
        }
        val chunks = decoder.accept(event("message_stop", """{"type":"message_stop"}""")).chunks +
            decoder.onClosed()
        val citations = chunks.filterIsInstance<StreamChunk.Annotations>()
            .flatMap { it.annotations }
            .filterIsInstance<UIMessageAnnotation.UrlCitation>()
        assertEquals(1, citations.size)
    }
}

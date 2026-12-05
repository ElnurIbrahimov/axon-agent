package me.rerere.ai.provider.providers.openai

import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessageAnnotation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-22 ten-lens L02-6 - the Responses API states web-search citations as
 * `response.output_text.annotation.added` events. Nothing handled them, so a web_search turn
 * lost every source link even though the request had asked for citations.
 */
class ResponseStreamAnnotationsTest {

    private fun event(type: String, data: String) = SseEvent(event = type, data = data)

    @Test
    fun `an annotation event becomes a url citation`() {
        val decoder = ResponseApiStreamDecoder()
        val chunks = decoder.accept(
            event(
                "response.output_text.annotation.added",
                """{"type":"response.output_text.annotation.added","item_id":"msg_1","content_index":0,"annotation":{"type":"url_citation","url":"https://example.com/b","title":"Example B"}}""",
            ),
        ).chunks + decoder.accept(
            event("response.completed", """{"type":"response.completed","response":{"id":"resp_1"}}"""),
        ).chunks

        val citation = chunks.filterIsInstance<StreamChunk.Annotations>()
            .flatMap { it.annotations }
            .filterIsInstance<UIMessageAnnotation.UrlCitation>()
            .single()
        assertEquals("https://example.com/b", citation.url)
        assertEquals("Example B", citation.title)
    }

    @Test
    fun `an annotation without a url is ignored`() {
        val decoder = ResponseApiStreamDecoder()
        val chunks = decoder.accept(
            event(
                "response.output_text.annotation.added",
                """{"type":"response.output_text.annotation.added","item_id":"msg_1","annotation":{"type":"file_citation","file_id":"f1"}}""",
            ),
        ).chunks
        assertTrue(chunks.none { it is StreamChunk.Annotations })
    }
}

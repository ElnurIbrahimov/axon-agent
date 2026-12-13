package me.rerere.ai.provider.providers.claude

import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 D3-M6 - an orphan `content_block_delta` (no matching start) used to abort the whole
 * reply through `error("Unknown content block index")`. Hosts behind OpenAI-compatible proxies
 * and resumed streams do emit them.
 */
class ClaudeStreamDecoderTest {

    private fun event(type: String, data: String) = SseEvent(event = type, data = data)

    @Test
    fun `an orphan text delta synthesizes its block and keeps the tokens`() {
        val result = ClaudeStreamDecoder().accept(
            event(
                "content_block_delta",
                """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hello"}}""",
            ),
        )
        assertTrue(result.chunks.any { it is StreamChunk.TextStart })
        assertEquals(
            "hello",
            result.chunks.filterIsInstance<StreamChunk.TextDelta>().single().text,
        )
    }

    @Test
    fun `a gateway that sends data lines without event names still streams the reply`() {
        // Proxies that drop the SSE event: line send only data with its type field.
        val decoder = ClaudeStreamDecoder()
        val chunks = listOf(
            """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hi there"}}""",
            """{"type":"content_block_stop","index":0}""",
        ).flatMap { decoder.accept(SseEvent(data = it)).chunks }

        assertEquals("hi there", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        assertTrue(decoder.accept(SseEvent(data = """{"type":"message_stop"}""")).completed)
    }

    @Test(expected = Exception::class)
    fun `an error sent as data only is still an error`() {
        ClaudeStreamDecoder().accept(SseEvent(data = """{"type":"error","error":{"type":"overloaded_error","message":"busy"}}"""))
    }

    @Test
    fun `an orphan tool fragment is ignored instead of aborting`() {
        val result = ClaudeStreamDecoder().accept(
            event(
                "content_block_delta",
                """{"type":"content_block_delta","index":3,"delta":{"type":"input_json_delta","partial_json":"{}"}}""",
            ),
        )
        assertTrue(result.chunks.isEmpty())
        assertEquals(false, result.completed)
    }

    @Test
    fun `an orphan stop is ignored`() {
        val result = ClaudeStreamDecoder().accept(
            event("content_block_stop", """{"type":"content_block_stop","index":7}"""),
        )
        assertTrue(result.chunks.isEmpty())
    }

    @Test
    fun `a null usage on a delta event is no usage, not a failed stream`() {
        // Some Anthropic-compatible relays send "usage": null on delta events; reading it as an
        // object threw and the transport ended the reply as a failure.
        val decoder = ClaudeStreamDecoder()
        val chunks = listOf(
            event("message_start", """{"type":"message_start","message":{"id":"m1","model":"relay","usage":null}}"""),
            event("content_block_start", """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}"""),
            event("content_block_delta", """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}"""),
            event("content_block_stop", """{"type":"content_block_stop","index":0}"""),
            event("message_delta", """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":null}"""),
        ).flatMap { decoder.accept(it).chunks }

        assertEquals("ok", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        assertTrue(chunks.none { it is StreamChunk.Usage })
        assertTrue(decoder.accept(event("message_stop", """{"type":"message_stop"}""")).completed)
    }
}

package me.rerere.ai.provider.stream

import java.io.IOException
import me.rerere.ai.provider.providers.claude.ClaudeStreamDecoder
import me.rerere.ai.provider.providers.google.GoogleStreamDecoder
import me.rerere.ai.provider.providers.openai.ChatCompletionsStreamDecoder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deep-10 C11 - every streaming transport must know whether its provider's terminal
 * marker was observed, so a clean close without it raises
 * [StreamClosedBeforeTerminalException] instead of accepting a truncated reply as success.
 */
class TerminalMarkerTest {

    @Test
    fun `chat completions marks finish_reason and DONE`() {
        val decoder = ChatCompletionsStreamDecoder()
        assertFalse(decoder.sawTerminalMarker)
        decoder.accept(SseEvent(data = """{"choices":[{"index":0,"delta":{"content":"hi"}}]}"""))
        assertFalse("partial output is not a terminal marker", decoder.sawTerminalMarker)
        decoder.accept(SseEvent(data = """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"""))
        assertTrue(decoder.sawTerminalMarker)

        val doneDecoder = ChatCompletionsStreamDecoder()
        doneDecoder.accept(SseEvent(data = "[DONE]"))
        assertTrue(doneDecoder.sawTerminalMarker)
    }

    @Test
    fun `claude marks stop_reason and message_stop`() {
        val decoder = ClaudeStreamDecoder()
        assertFalse(decoder.sawTerminalMarker)
        decoder.accept(SseEvent(event = "ping", data = """{"type":"ping"}"""))
        assertFalse(decoder.sawTerminalMarker)
        decoder.accept(SseEvent(event = "message_delta", data = """{"delta":{"stop_reason":"end_turn"}}"""))
        assertTrue(decoder.sawTerminalMarker)

        val stopDecoder = ClaudeStreamDecoder()
        stopDecoder.accept(SseEvent(event = "message_stop", data = """{"type":"message_stop"}"""))
        assertTrue(stopDecoder.sawTerminalMarker)
    }

    @Test
    fun `google marks candidate finishReason`() {
        val decoder = GoogleStreamDecoder(responseId = "t", model = "m")
        assertFalse(decoder.sawTerminalMarker)
        decoder.accept(SseEvent(data = """{"candidates":[{"content":{"parts":[{"text":"hi"}]}}]}"""))
        assertFalse(decoder.sawTerminalMarker)
        decoder.accept(SseEvent(data = """{"candidates":[{"finishReason":"STOP"}]}"""))
        assertTrue(decoder.sawTerminalMarker)
    }

    @Test
    fun `the truncation failure is an IOException`() {
        // Reflection keeps this a real hierarchy check; `is IOException` on a concrete type
        // is always true and warns (P2.4.3 turns test warnings into errors).
        assertTrue(
            IOException::class.java.isAssignableFrom(StreamClosedBeforeTerminalException::class.java),
        )
        assertTrue(StreamClosedBeforeTerminalException().message!!.contains("completion marker"))
    }
}

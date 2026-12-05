package me.rerere.ai.ui

import me.rerere.ai.core.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-22 ten-lens L02-7 - every decoder computed a terminal reason and the handler threw
 * it away, so `length` / `max_tokens` / `content_filter` were indistinguishable from a natural
 * end once the turn was persisted (and in cron/run rows, which read the stored message).
 */
class FinishReasonPersistenceTest {

    private fun handled(vararg chunks: StreamChunk): UIMessage {
        val handler = StreamChunkHandler()
        var messages = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()))
        chunks.forEach { messages = handler.handle(messages, it) }
        return messages.last()
    }

    @Test
    fun `a truncating finish reason is persisted and detectable`() {
        val message = handled(
            StreamChunk.TextStart("t"),
            StreamChunk.TextDelta("t", "partial ans"),
            StreamChunk.Finish(finishReason = "length"),
        )
        assertEquals("length", message.finishReason)
        assertTrue(message.wasTruncated())
    }

    @Test
    fun `a natural stop is not flagged as truncated`() {
        val message = handled(
            StreamChunk.TextStart("t"),
            StreamChunk.TextDelta("t", "done"),
            StreamChunk.Finish(finishReason = "stop"),
        )
        assertFalse(message.wasTruncated())
    }

    @Test
    fun `a safety stop counts as truncated`() {
        val message = handled(StreamChunk.Finish(finishReason = "content_filter"))
        assertTrue(message.wasTruncated())
    }

    @Test
    fun `a DeepSeek interruption counts as truncated`() {
        for (reason in listOf("aborted", "insufficient_system_resource")) {
            val message = handled(
                StreamChunk.TextStart("t"),
                StreamChunk.TextDelta("t", "partial ans"),
                StreamChunk.Finish(finishReason = reason),
            )
            assertTrue("'$reason' must be wasTruncated", message.wasTruncated())
        }
    }

    @Test
    fun `an absent reason leaves the message untouched`() {
        val message = handled(StreamChunk.TextStart("t"), StreamChunk.Finish())
        assertNull(message.finishReason)
        assertFalse(message.wasTruncated())
    }

    @Test
    fun `the non-stream path persists the reason too`() {
        val messages = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()))
            .handleTextGenerationResult(
                me.rerere.ai.provider.TextGenerationResult(
                    id = "r",
                    model = "m",
                    message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("x"))),
                    finishReason = "max_tokens",
                ),
            )
        assertTrue(messages.last().wasTruncated())
    }
}

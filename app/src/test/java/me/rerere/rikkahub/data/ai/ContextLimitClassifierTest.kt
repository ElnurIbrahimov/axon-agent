package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-22 ten-lens L01-7 - there used to be two classifiers with different marker sets, so a
 * failure one recognised and the other did not behaved inconsistently (the loop failed over
 * while the compaction retry stayed silent, or the reverse). One predicate now serves both.
 */
class ContextLimitClassifierTest {

    @Test
    fun `openai style messages match`() {
        assertTrue(RuntimeException("This model's maximum context length is 8192 tokens").isContextLimitError())
        assertTrue(RuntimeException("context_length_exceeded").isContextLimitError())
    }

    @Test
    fun `anthropic and google style messages match`() {
        assertTrue(RuntimeException("prompt is too long: 210000 tokens > 200000 maximum").isContextLimitError())
        assertTrue(RuntimeException("The input token count exceeds the maximum number of tokens allowed").isContextLimitError())
    }

    @Test
    fun `native llama cpp prefill and decode failures match`() {
        assertTrue(RuntimeException("prompt does not fit the context").isContextLimitError())
        assertTrue(RuntimeException("ran out of context while generating").isContextLimitError())
    }

    @Test
    fun `llama-server's context overflow matches`() {
        assertTrue(
            RuntimeException(
                "request (9120 tokens) exceeds the available context size (8192 tokens), try increasing it",
            ).isContextLimitError(),
        )
        assertTrue(RuntimeException("the request exceeds the available context size, try increasing it").isContextLimitError())
        assertTrue(RuntimeException("{\"type\":\"exceed_context_size_error\"}").isContextLimitError())
    }

    @Test
    fun `a message that only names the context size is not an overflow`() {
        assertFalse(RuntimeException("invalid context size: must be a multiple of 256").isContextLimitError())
        assertFalse(RuntimeException("failed to set context size").isContextLimitError())
        assertTrue(RuntimeException("context size has been exceeded").isContextLimitError())
    }

    @Test
    fun `a nested cause is inspected`() {
        val wrapped = RuntimeException("request failed", RuntimeException("maximum context window exceeded"))
        assertTrue(wrapped.isContextLimitError())
    }

    @Test
    fun `unrelated failures do not match`() {
        assertFalse(RuntimeException("connection reset").isContextLimitError())
        assertFalse(RuntimeException("unsupported parameter temperature").isContextLimitError())
    }
}

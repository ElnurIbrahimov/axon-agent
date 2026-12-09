package me.rerere.rikkahub.data.ai

import me.rerere.ai.provider.providers.openai.ResponseStreamErrorException
import me.rerere.ai.util.HttpException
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

    // The texts as LiteRT-LM's native library (0.13 and 0.20) writes them, with the status the
    // SDK puts in front ("Status Code: 3. Message: ...", or the absl name).
    @Test
    fun `LiteRT's own context overflows match`() {
        assertTrue(
            RuntimeException(
                "Status Code: 3. Message: Input token ids are too long. Exceeding the maximum number of tokens allowed: 4610 >= 4096",
            ).isContextLimitError(),
        )
        assertTrue(RuntimeException("RESOURCE_EXHAUSTED: Max number of tokens reached, the context window is full.").isContextLimitError())
        assertTrue(RuntimeException("RESOURCE_EXHAUSTED: Max number of tokens reached.").isContextLimitError())
        assertTrue(RuntimeException("Failed to run decode: RESOURCE_EXHAUSTED: Reached maximum number of tokens.").isContextLimitError())
        assertTrue(RuntimeException("Task finished with state MaxNumTokensReached").isContextLimitError())
        assertTrue(RuntimeException("INVALID_ARGUMENT: Input length (5120) exceeds max_num_tokens (4096)").isContextLimitError())
        assertTrue(RuntimeException("Not enough space left in the context window for the input: 812").isContextLimitError())
        assertTrue(RuntimeException("Its width 5000 exceeds the KV cache size 4096").isContextLimitError())
    }

    @Test
    fun `LiteRT's translated overflow is still known by its cause`() {
        // LiteRtProvider rewrites the text for the chat and keeps the SDK's error as the cause.
        val translated = RuntimeException(
            "This model can only hold 4096 tokens of context, but the conversation needs 4610.",
            RuntimeException("Input token ids are too long. Exceeding the maximum number of tokens allowed: 4610 >= 4096"),
        )
        assertTrue(translated.isContextLimitError())
    }

    @Test
    fun `RESOURCE_EXHAUSTED alone is no overflow`() {
        // LiteRT out of GPU memory: a smaller context would load, the chat is not too long.
        assertFalse(
            RuntimeException(
                "RESOURCE_EXHAUSTED: Not enough GPU memory: need 812 MB (512 MB available). Try reducing the context size.",
            ).isContextLimitError(),
        )
        // Google's spent quota.
        assertFalse(RuntimeException("RESOURCE_EXHAUSTED: Quota exceeded for this project, try again later").isContextLimitError())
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

    // A rate limit, a sign-in problem or a missing model keeps its own handling (wait and retry,
    // the error card) even when its text talks about tokens: it must not squash the chat.
    @Test
    fun `overflow words on a rate limit, sign-in or missing-model status are not an overflow`() {
        val words = "Request rejected: too many tokens for the context window right now"
        assertFalse(HttpException(words, 429).isContextLimitError())
        assertFalse(HttpException(words, 401).isContextLimitError())
        assertFalse(HttpException(words, 404).isContextLimitError())
        assertFalse(RuntimeException("request failed", HttpException(words, 429)).isContextLimitError())
    }

    @Test
    fun `a rate-limited in-stream error that names a token limit is not an overflow`() {
        val failure = ResponseStreamErrorException(
            code = "rate_limit_exceeded",
            message = "Rate limit reached: token limit per minute used up, try again shortly",
            statusCode = 429,
        )
        assertFalse(failure.isContextLimitError())
    }

    @Test
    fun `the same words on a 400 are an overflow`() {
        assertTrue(HttpException("Request rejected: too many tokens for the context window right now", 400).isContextLimitError())
        assertTrue(HttpException("This model's maximum context length is 8192 tokens", 400).isContextLimitError())
        // A server error keeps its words: a provider may report an overflow as a 5xx.
        assertTrue(HttpException("prompt is too long for this model", 500).isContextLimitError())
    }

    @Test
    fun `an answer-size refusal is not an overflow`() {
        assertFalse(HttpException("max_tokens: 90000 is above the maximum tokens this model can write", 400).isContextLimitError())
        assertFalse(HttpException("max_tokens exceeds the model's output limit of 8192", 400).isContextLimitError())
    }
}

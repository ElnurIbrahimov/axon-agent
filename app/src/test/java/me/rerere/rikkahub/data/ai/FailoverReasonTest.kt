package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import me.rerere.ai.provider.stream.StreamClosedBeforeTerminalException
import me.rerere.ai.util.HttpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * deep-20 C22 (L03) - the failover-reason matrix: transport failures (including a stream
 * that closed before its terminal marker) fail over; deterministic auth/request failures
 * and user cancellation never do.
 */
class FailoverReasonTest {

    @Test
    fun `stream closed before terminal is a connection error`() {
        assertEquals("connection error", failoverReasonFor(StreamClosedBeforeTerminalException()))
    }

    @Test
    fun `a cut Responses stream fails over like the others`() {
        // The Responses transport (OpenAI Responses, Codex, Grok) ends a stream that closed before
        // response.completed with its own IOException, carrying the truncation as its cause. It
        // used to carry none, so a cut there ended the turn while the same cut on Claude, Gemini
        // or chat completions switched to the fallback model.
        val cut = java.io.IOException(
            "Response stream closed before completion after partial output",
            StreamClosedBeforeTerminalException(),
        )
        assertEquals("connection error", failoverReasonFor(cut))
        assertNull(
            "without the truncation cause it does not fail over",
            failoverReasonFor(java.io.IOException("Response stream closed before completion after partial output")),
        )
    }

    @Test
    fun `nested transport cause still classifies`() {
        val nested = RuntimeException("wrap", java.net.SocketTimeoutException("timeout"))
        assertEquals("connection error", failoverReasonFor(nested))
    }

    @Test
    fun `cancellation is never a failover`() {
        assertNull(failoverReasonFor(CancellationException("stop")))
    }

    // 2026-10-22 ten-lens L01-2 - REVERSES the earlier "auth never fails over" pin. A rejected
    // credential says nothing about the FALLBACK, which carries its own key: ending the turn
    // left every message erroring until the user re-keyed, while ProviderRegistry had already
    // parked the failing key. A malformed request (400) stays deterministic - it would fail the
    // same way everywhere.
    @Test
    fun `a rejected credential fails over to a key that might still work`() {
        assertEquals(
            "stale item reference",
            failoverReasonFor(HttpException("Item with id 'rs_68a1' not found. Items are not persisted when `store` is set to false.", 404)),
        )
        assertEquals("model not found", failoverReasonFor(HttpException("The model `gpt-9` does not exist", 404)))
        assertEquals("auth rejected (401)", failoverReasonFor(HttpException("unauthorized", 401)))
        assertEquals("auth rejected (402)", failoverReasonFor(HttpException("payment", 402)))
        assertEquals("auth rejected (403)", failoverReasonFor(HttpException("forbidden", 403)))
    }

    @Test
    fun `a context-limit 400 fails over to a model with a bigger window`() {
        // OpenAI/Anthropic/Gemini all answer a too-long request with HTTP 400; the status branch
        // returned null before the context-limit check was reached.
        assertEquals(
            "context limit",
            failoverReasonFor(HttpException("This model's maximum context length is 128000 tokens", 400)),
        )
        assertEquals("context limit", failoverReasonFor(HttpException("prompt is too long: 210000 tokens > 200000", 400)))
    }

    @org.junit.Test
    fun `a malformed request stays deterministic`() {
        assertNull(failoverReasonFor(HttpException("bad request", 400)))
    }

    @Test
    fun `rate limit and server errors fail over`() {
        assertEquals("rate limited", failoverReasonFor(HttpException("rl", 429)))
        assertEquals("server error 503", failoverReasonFor(HttpException("down", 503)))
    }

    // 2026-10-22 ten-lens L02-4 - in-stream provider errors carry no HTTP status of their own;
    // the transient codes now map to one so they can fail over.
    @Test
    fun `a rate-limited in-stream provider error fails over`() {
        assertEquals(
            "rate limited",
            failoverReasonFor(
                me.rerere.ai.provider.providers.openai.ResponseStreamErrorException(
                    code = "rate_limit_exceeded",
                    message = "slow down",
                    statusCode = 429,
                ),
            ),
        )
    }

    @Test
    fun `an overloaded in-stream provider error fails over`() {
        assertEquals(
            "server error 529",
            failoverReasonFor(
                me.rerere.ai.provider.providers.openai.ResponseStreamErrorException(
                    code = "overloaded_error",
                    message = "overloaded",
                    statusCode = 529,
                ),
            ),
        )
    }

    @Test
    fun `a deterministic in-stream provider error never fails over`() {
        assertNull(
            failoverReasonFor(
                me.rerere.ai.provider.providers.openai.ResponseStreamErrorException(
                    code = "invalid_request_error",
                    message = "bad payload",
                ),
            ),
        )
    }
}

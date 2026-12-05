package me.rerere.ai.provider.providers.claude

import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.util.HttpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-22 ten-lens L02-4 - an in-stream Anthropic error must carry the HTTP status its
 * transient type implies, or cross-provider failover cannot see it.
 *
 * `failoverReasonFor` reads `HttpException.statusCode` from the cause chain. rate_limit_error
 * and overloaded_error were left status-less ("unknown -> retryable" for the in-provider
 * retry), so a rate-limited or overloaded primary ended the turn - even when a healthy
 * fallback provider was configured and would have answered.
 */
class ClaudeStreamErrorTypeTest {

    private fun errorEvent(type: String, message: String): SseEvent = SseEvent(
        event = "error",
        data = """{"type":"error","error":{"type":"$type","message":"$message"}}""",
    )

    private fun statusOf(type: String): Int? {
        val decoder = ClaudeStreamDecoder()
        val failure = assertThrows(Throwable::class.java) { decoder.accept(errorEvent(type, "x")) }
        assertTrue("expected a status-carrying exception, got $failure", failure is HttpException)
        return (failure as HttpException).statusCode
    }

    @Test
    fun `rate limit errors map to 429 so they can fail over`() {
        assertEquals(429, statusOf("rate_limit_error"))
    }

    @Test
    fun `overloaded errors map to a 5xx so they can fail over`() {
        assertEquals(529, statusOf("overloaded_error"))
    }

    @Test
    fun `authentication errors stay deterministic`() {
        assertEquals(401, statusOf("authentication_error"))
    }

    @Test
    fun `unknown error types stay status-less and retryable`() {
        assertNull(statusOf("some_new_error_type"))
    }
}

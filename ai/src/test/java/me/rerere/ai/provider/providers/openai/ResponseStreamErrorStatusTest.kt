package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 2026-10-22 ten-lens L02-4 - transient in-stream Responses error codes must carry a status.
 *
 * The exception already existed but kept only the raw string code, so `failoverReasonFor`
 * (which reads a status from the cause chain) treated a rate-limited or overloaded stream as
 * a plain error and ended the turn instead of failing over.
 */
class ResponseStreamErrorStatusTest {

    @Test
    fun `rate limit and quota codes map to 429`() {
        assertEquals(429, responseStreamErrorStatus("rate_limit_exceeded"))
        assertEquals(429, responseStreamErrorStatus("insufficient_quota"))
        assertEquals(429, responseStreamErrorStatus("RATE_LIMIT_ERROR"))
    }

    @Test
    fun `overloaded and server errors map to 5xx`() {
        assertEquals(529, responseStreamErrorStatus("overloaded_error"))
        assertEquals(500, responseStreamErrorStatus("server_error"))
        assertEquals(500, responseStreamErrorStatus("internal_error"))
    }

    @Test
    fun `context length and unknown codes stay status-less`() {
        // The compaction path owns context-length failures; giving them a 400 here would
        // short-circuit failoverReasonFor before its isContextLimitFailure check.
        assertNull(responseStreamErrorStatus("context_length_exceeded"))
        assertNull(responseStreamErrorStatus("invalid_request_error"))
        assertNull(responseStreamErrorStatus(null))
    }

    @Test
    fun `the parsed exception carries the status`() {
        val payload = Json.parseToJsonElement(
            """{"type":"error","error":{"code":"rate_limit_exceeded","message":"slow down"}}""",
        ).jsonObject
        val failure = parseResponseStreamError(payload, null)
        assertEquals(429, failure.statusCode)
        assertEquals("rate_limit_exceeded", failure.code)
    }
}

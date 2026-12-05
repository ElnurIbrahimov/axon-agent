package me.rerere.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 09-F1 - the shared HTTP-failure classification every engine now routes through:
 * provider-side and transient statuses cascade in runSearchChain, deterministic client
 * errors (400/422) stay fatal, 404 cascades (ten-lens 2026-10-11 L3-03), and the engine's
 * original message survives either way.
 */
class SearchFailureClassificationTest {

    @Test
    fun `provider-side and transient statuses are retryable`() {
        for (code in listOf(401, 402, 403, 404, 408, 409, 423, 425, 429, 500, 502, 503, 504)) {
            assertTrue("$code should be retryable", isRetryableSearchStatus(code))
            assertTrue(
                "$code should classify as SearchRetryableException",
                retryableSearchFailureOrNull(code, "any message") is SearchRetryableException,
            )
        }
    }

    @Test
    fun `client-side statuses stay fatal`() {
        for (code in listOf(400, 422)) {
            assertNull("$code must not be retryable", retryableSearchFailureOrNull(code, "x"))
            val failure = runCatching { searchResponseFailed(code, "engine failed #$code") }.exceptionOrNull()
            assertTrue("$code must fail fatally", failure is IllegalStateException)
            assertEquals("engine failed #$code", failure!!.message)
        }
    }

    @Test
    fun `retryable failures keep the engine message`() {
        val failure = runCatching {
            searchResponseFailed(429, "Tavily search failed with code 429: Too Many Requests")
        }.exceptionOrNull()
        assertTrue(failure is SearchRetryableException)
        assertEquals("Tavily search failed with code 429: Too Many Requests", failure!!.message)
    }

    @Test
    fun `a body preview gives the length and only the first 200 characters`() {
        val body = "x".repeat(200) + "SECRET-TAIL" + "y".repeat(500_000)
        assertEquals("500211 chars: " + "x".repeat(200), bodyPreview(body))
        assertEquals("5 chars: short", bodyPreview("short"))
        assertEquals("0 chars: ", bodyPreview(""))
    }
}

package me.rerere.search

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Free-search round (Phase B) pins: SearXNG HTTP failures are classified so the fallback
 * chain can cascade on refusals (429/403/503/5xx) and missing endpoints (404, ten-lens
 * 2026-10-11 L3-03) but never on deterministic client errors (400/422), and the
 * rate-limit exception is retryable after its re-parent onto [SearchRetryableException].
 */
class SearxngStatusClassificationTest {

    @Test
    fun `refusal and server-side statuses are retryable`() {
        for (code in listOf(403, 404, 429, 503, 500, 502)) {
            assertTrue("$code should be retryable", searxngFailureFor(code) is SearchRetryableException)
        }
    }

    @Test
    fun `client-side statuses are not retryable`() {
        for (code in listOf(400, 422)) {
            assertTrue("$code must not be retryable", searxngFailureFor(code) !is SearchRetryableException)
        }
    }

    @Test
    fun `rate limit exception is retryable`() {
        assertTrue(SearchRateLimitedException("x") is SearchRetryableException)
    }

    @Test
    fun `decode failures and unresponsive empty answers are retryable`() {
        // 09-F3 - a 2xx body that is not JSON (proxy interstitial) must cascade, and an
        // empty answer whose engines were all unresponsive is not a genuine "no results".
        val decodeFailure = runCatching { decodeSearXNGResponse("<html>challenge</html>") }.exceptionOrNull()
        assertTrue(decodeFailure is SearchRetryableException)

        val genuineEmpty = decodeSearXNGResponse("""{"results":[]}""")
        assertNull(searxngUnresponsiveReason(genuineEmpty))

        val unresponsive = decodeSearXNGResponse(
            """{"results":[],"unresponsive_engines":[["brave","timeout"],["ddg","403"]]}"""
        )
        val reason = searxngUnresponsiveReason(unresponsive)
        assertTrue(reason != null && "brave" in reason)

        val answered = decodeSearXNGResponse(
            """{"results":[{"url":"https://e.com","title":"t","content":"c"}],"unresponsive_engines":[["brave","timeout"]]}"""
        )
        assertNull(searxngUnresponsiveReason(answered))
    }
}

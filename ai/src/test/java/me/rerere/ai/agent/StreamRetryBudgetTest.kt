package me.rerere.ai.agent

import me.rerere.ai.util.HttpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P2.3.3 / P2.1.1 stage 1 - the retry-budget policy now lives in :ai and is
 * tested without Android: hint parsing (JSON/text/nested causes), capped hint + bounded
 * jitter, and the accumulated-wait budget.
 */
class StreamRetryBudgetTest {

    @Test
    fun `retry-after hints are parsed from JSON and text messages`() {
        assertEquals(
            5_000L,
            StreamRetryBudget.retryAfterMillis(HttpException("""{"retry_after": 5}""", 429)),
        )
        assertEquals(
            3_000L,
            StreamRetryBudget.retryAfterMillis(HttpException("Rate limited; Retry-After: 3 seconds", 429)),
        )
        assertEquals(
            7_000L,
            StreamRetryBudget.retryAfterMillis(
                RuntimeException("wrapper", HttpException("retry_after_seconds=7", 503)),
            ),
        )
        assertNull(StreamRetryBudget.retryAfterMillis(HttpException("plain failure", 500)))
    }

    @Test
    fun `retry delay honours the hint and adds bounded jitter`() {
        assertEquals(750L, StreamRetryBudget.delayMs(0))
        assertEquals(600L, StreamRetryBudget.delayMs(3, retryAfterMs = 500, jitterMs = 100))
        assertEquals(
            "hint capped",
            StreamRetryBudget.RETRY_AFTER_CAP_MS + StreamRetryBudget.MAX_JITTER_MS,
            StreamRetryBudget.delayMs(0, retryAfterMs = 10 * 60_000, jitterMs = 10_000),
        )
        assertTrue(
            "jitter is bounded",
            StreamRetryBudget.delayMs(0, jitterMs = 1_000) <=
                StreamRetryBudget.MAX_DELAY_MS + StreamRetryBudget.MAX_JITTER_MS,
        )
    }

    @Test
    fun `the total retry wait budget stops the loop`() {
        assertTrue(StreamRetryBudget.withinBudget(0, StreamRetryBudget.TOTAL_WAIT_CAP_MS))
        assertFalse(StreamRetryBudget.withinBudget(29_000, 2_000))
        assertFalse(StreamRetryBudget.withinBudget(StreamRetryBudget.TOTAL_WAIT_CAP_MS, 1))
    }
}

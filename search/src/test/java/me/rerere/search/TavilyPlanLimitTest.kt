package me.rerere.search

import me.rerere.ai.util.FailedKeyStore
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.markFailedForHttpStatus
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Tavily answers a spent key with 432 (key or plan limit) or 433 (pay-as-you-go limit), per docs.tavily.com. */
class TavilyPlanLimitTest {

    @Before
    fun setUp() = FailedKeyStore.resetForTest()

    @After
    fun tearDown() = FailedKeyStore.resetForTest()

    private fun parkedForMs(code: Int): Long {
        val before = System.currentTimeMillis()
        KeyRoulette.default().markFailedForHttpStatus("tavily-1", "key-a", TavilySearchService.keyFailureStatus(code))
        val until = FailedKeyStore.parkedUntil("tavily-1", listOf("key-a", "key-b")).getValue("key-a")
        return until - before
    }

    @Test
    fun `a 432 parks the key for the quota time`() {
        assertTrue(parkedForMs(432) in 29 * 60_000L..30 * 60_000L + 1_000L)
    }

    @Test
    fun `a 433 parks the key for the quota time`() {
        assertTrue(parkedForMs(433) in 29 * 60_000L..30 * 60_000L + 1_000L)
    }

    @Test
    fun `a bad request leaves the key in rotation`() {
        assertTrue(parkedForMs(400) <= 0L)
    }

    @Test
    fun `a 432 or 433 reply is retryable, so the chain falls back`() {
        assertTrue(TavilySearchService.failureFor(432, "m") is SearchRetryableException)
        assertTrue(TavilySearchService.failureFor(433, "m") is SearchRetryableException)
        assertTrue("other statuses keep their classification", TavilySearchService.failureFor(401, "m") is SearchRetryableException)
        assertTrue("a bad request still stops the chain", TavilySearchService.failureFor(400, "m") is IllegalStateException)
    }
}

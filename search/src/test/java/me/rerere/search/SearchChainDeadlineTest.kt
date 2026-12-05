package me.rerere.search

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.4.1 - a hung primary must not starve the fallback cascade, and a
 * cascade cut by the caller's deadline must report itself as TRUNCATED (a timeout), not as
 * "all providers failed" / "nothing found".
 */
class SearchChainDeadlineTest {

    private fun candidate(
        name: String,
        block: suspend () -> Result<SearchResult>,
    ): SearchChainCandidate = SearchChainCandidate(SearchServiceOptions.DuckDuckGoOptions(), name) { _, _ -> block() }

    private fun emptySuccess(): Result<SearchResult> = Result.success(SearchResult(items = emptyList()))

    @Test
    fun `hung primary does not starve a slow but healthy secondary`() = runBlocking {
        val primary = candidate("hung") {
            delay(60_000)
            emptySuccess()
        }
        val secondary = candidate("slow-ok") {
            delay(200)
            emptySuccess()
        }
        val outcome = runSearchChain(
            candidates = listOf(primary, secondary),
            primaryIndex = 0,
            params = kotlinx.serialization.json.JsonObject(emptyMap()),
            commonOptions = SearchCommonOptions(),
            perCandidateTimeoutMs = 500,
            deadlineMs = System.currentTimeMillis() + 5_000,
        )
        val success = outcome.getOrNull()
        assertNotNull("secondary must answer after the primary is abandoned", success)
        assertEquals("slow-ok", success!!.answeredBy)
        assertTrue("the abandoned primary is reported", success.failedAttempts.any { it.contains("timed out") })
        assertTrue("an answered cascade is not truncated", !success.truncated)
    }

    @Test
    fun `a deadline-expired cascade is truncated, not an empty answer`() = runBlocking {
        val candidates = (1..2).map { index ->
            candidate("slow-$index") {
                delay(10_000)
                emptySuccess()
            }
        }
        val outcome = runSearchChain(
            candidates = candidates,
            primaryIndex = 0,
            params = kotlinx.serialization.json.JsonObject(emptyMap()),
            commonOptions = SearchCommonOptions(),
            perCandidateTimeoutMs = 100,
            deadlineMs = System.currentTimeMillis() + 150,
        )
        val error = outcome.exceptionOrNull()
        assertNotNull("a truncated cascade fails instead of pretending empty", error)
        assertTrue(
            "the failure names the deadline: ${error?.message}",
            error is SearchTimedOutException,
        )
    }

    @Test
    fun `no deadline keeps the classic all-failed behaviour`() = runBlocking {
        val candidates = (1..2).map { index ->
            candidate("bad-$index") { Result.failure(SearchRetryableException("down")) }
        }
        val outcome = runSearchChain(
            candidates = candidates,
            primaryIndex = 0,
            params = kotlinx.serialization.json.JsonObject(emptyMap()),
            commonOptions = SearchCommonOptions(),
        )
        assertTrue(outcome.exceptionOrNull() is SearchRetryableException)
        assertTrue(!outcome.isSuccess)
    }
}

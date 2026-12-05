package me.rerere.search

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.search.net.SearchEngineGate
import me.rerere.search.net.SearchEngineHealth
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * An engine's own breaker refusing a query locally (no request sent) was booked as a new failure:
 * it armed the shared cooldown and counted toward FAILING on every refused query.
 */
class SearchChainBreakerTest {

    private val params = buildJsonObject { put("query", "battery prices") }
    private val alphaId = Uuid.random()

    @Before
    fun setUp() {
        SearchEngineGate.reset()
        SearchEngineHealth.reset()
    }

    @After
    fun tearDown() {
        SearchEngineGate.reset()
        SearchEngineHealth.reset()
    }

    @Test
    fun `a breaker refusal is not booked as a new failure`() = runBlocking {
        val alpha = SearchChainCandidate(SearchServiceOptions.DuckDuckGoOptions(id = alphaId), "Alpha") { _, _ ->
            Result.failure(SearchBreakerOpenException("open"))
        }
        val bravo = SearchChainCandidate(SearchServiceOptions.DuckDuckGoOptions(id = Uuid.random()), "Bravo") { _, _ ->
            Result.success(SearchResult(items = listOf(SearchResult.SearchResultItem(title = "b", url = "https://b.example", text = "b"))))
        }

        assertEquals("Bravo", runSearchChain(listOf(alpha, bravo), 0, params, SearchCommonOptions()).getOrThrow().answeredBy)

        assertEquals(0L, SearchEngineGate.cooldownRemainingMs(alphaId.toString()))
        assertEquals(null, SearchEngineHealth.snapshots.value[alphaId.toString()]?.lastReason)
    }
}

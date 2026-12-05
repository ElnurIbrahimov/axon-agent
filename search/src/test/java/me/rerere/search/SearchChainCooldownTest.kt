package me.rerere.search

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.search.net.SearchEngineGate
import me.rerere.search.net.SearchEngineHealth
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * A cooling engine is refused by the gate without being called. The chain then booked that
 * refusal as a fresh failure: each refused call doubled the cooldown and counted toward FAILING,
 * so an engine that failed once could stay locked out (and shown as broken) for a minute.
 */
class SearchChainCooldownTest {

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
    fun `refusals during a cooldown do not extend it or mark the engine failing`() = runBlocking {
        val alphaCalls = mutableListOf<Unit>()
        val alpha = SearchChainCandidate(SearchServiceOptions.DuckDuckGoOptions(id = alphaId), "Alpha") { _, _ ->
            alphaCalls += Unit
            Result.success(SearchResult(items = emptyList()))
        }
        val bravo = SearchChainCandidate(SearchServiceOptions.DuckDuckGoOptions(id = Uuid.random()), "Bravo") { _, _ ->
            Result.success(SearchResult(items = listOf(SearchResult.SearchResultItem(title = "b", url = "https://b.example", text = "b"))))
        }
        // One real failure arms the first, shortest cooldown.
        SearchEngineGate.recordFailure(alphaId.toString())

        repeat(3) {
            assertEquals("Bravo", runSearchChain(listOf(alpha, bravo), 0, params, SearchCommonOptions()).getOrThrow().answeredBy)
        }

        assertTrue("the cooling engine is never called", alphaCalls.isEmpty())
        assertTrue(
            "the cooldown is still the first one",
            SearchEngineGate.cooldownRemainingMs(alphaId.toString()) <= SearchEngineGate.backoffMillisFor(1),
        )
        assertNotEquals(SearchEngineHealth.State.FAILING, SearchEngineHealth.snapshots.value[alphaId.toString()]?.state)
    }
}

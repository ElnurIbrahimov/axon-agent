package me.rerere.search

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Free-search round (Phase C) pins: primary-first ordering, cascade rules (retryable only),
 * the genuine-empty stop, cache short-circuiting, aggregated failure text and fetch-time
 * retrievedAt stamping.
 */
class SearchChainTest {

    private val params = buildJsonObject { put("query", "kotlin coroutines") }
    private val common = SearchCommonOptions()

    private fun answer(title: String) = SearchResult(
        items = listOf(
            SearchResult.SearchResultItem(title = title, url = "https://e.com/$title", text = "snippet")
        ),
    )

    private inner class Fake(
        val label: String,
        private val id: Uuid = Uuid.random(),
        private val behavior: () -> Result<SearchResult>,
    ) {
        val calls = mutableListOf<String>()
        val candidate: SearchChainCandidate
            get() = SearchChainCandidate(
                options = SearchServiceOptions.DuckDuckGoOptions(id = id),
                displayName = label,
            ) { _, _ ->
                calls.add(label)
                behavior()
            }
    }

    private fun run(
        candidates: List<SearchChainCandidate>,
        primaryIndex: Int = 0,
        cache: SearchResultCache? = null,
    ) = runBlocking {
        runSearchChain(candidates, primaryIndex, params, common, cache)
    }

    @Test
    fun `out-of-range result size is clamped before the engine`() = runBlocking {
        // deep-10 09-F6 - a negative resultSize threw inside take() (classified fatal, so
        // every search failed) and 0 read as an anti-bot empty; the chain clamps once, in
        // front of both the engines and the cache key.
        var seen: SearchCommonOptions? = null
        val candidate = SearchChainCandidate(
            options = SearchServiceOptions.DuckDuckGoOptions(id = Uuid.random()),
            displayName = "Alpha",
        ) { _, options ->
            seen = options
            Result.success(answer("alpha"))
        }
        assertTrue(runSearchChain(listOf(candidate), 0, params, SearchCommonOptions(resultSize = -5)).isSuccess)
        assertEquals(1, seen!!.resultSize)
        assertTrue(runSearchChain(listOf(candidate), 0, params, SearchCommonOptions(resultSize = 999)).isSuccess)
        assertEquals(50, seen!!.resultSize)
    }

    @Test
    fun `primary success does not touch later candidates`() {
        val a = Fake("Alpha") { Result.success(answer("alpha")) }
        val b = Fake("Bravo") { Result.success(answer("bravo")) }
        val outcome = run(listOf(a.candidate, b.candidate)).getOrThrow()
        assertEquals("Alpha", outcome.answeredBy)
        assertTrue(outcome.failedAttempts.isEmpty())
        assertEquals(listOf("Alpha"), a.calls)
        assertTrue(b.calls.isEmpty())
    }

    @Test
    fun `retryable failure cascades to the next candidate in list order`() {
        val a = Fake("Alpha") { Result.failure(SearchRateLimitedException("blocked")) }
        val b = Fake("Bravo") { Result.success(answer("bravo")) }
        val outcome = run(listOf(a.candidate, b.candidate)).getOrThrow()
        assertEquals("Bravo", outcome.answeredBy)
        assertEquals(listOf("Alpha: rate-limited"), outcome.failedAttempts)
        assertEquals(listOf("Alpha", "Bravo"), a.calls + b.calls)
    }

    @Test
    fun `a fallback that ignores recency means the answer was not restricted`() {
        val ddg = SearchChainCandidate(SearchServiceOptions.DuckDuckGoOptions(), "DuckDuckGo") { _, _ ->
            Result.failure(SearchRateLimitedException("blocked"))
        }
        val tavilyOptions = SearchServiceOptions.TavilyOptions()
        val tavily = SearchChainCandidate(tavilyOptions, "Tavily") { _, _ -> Result.success(answer("tavily")) }
        val recent = buildJsonObject { put("query", "kotlin coroutines"); put("recency", "week") }
        val outcome = runBlocking { runSearchChain(listOf(ddg, tavily), 0, recent, common) }.getOrThrow()
        assertEquals(tavilyOptions, outcome.answeredWith)
        assertFalse(recencyAppliedBy(listOf(outcome.answeredWith), "week"))
    }

    @Test
    fun `non-retryable failure stops the chain immediately`() {
        val a = Fake("Alpha") { Result.failure(IllegalStateException("bad request")) }
        val b = Fake("Bravo") { Result.success(answer("bravo")) }
        val result = run(listOf(a.candidate, b.candidate))
        assertTrue(result.isFailure)
        assertTrue(b.calls.isEmpty())
    }

    @Test
    fun `all retryable failures aggregate into one error`() {
        val a = Fake("Alpha") { Result.failure(SearchRateLimitedException("blocked")) }
        val b = Fake("Bravo") { Result.failure(java.io.IOException("no route")) }
        val error = run(listOf(a.candidate, b.candidate)).exceptionOrNull()
        assertTrue(error is SearchRetryableException)
        val message = error!!.message!!
        assertTrue(message.contains("Alpha: rate-limited"))
        assertTrue(message.contains("Bravo: network error"))
    }

    @Test
    fun `genuine empty stops the chain`() {
        val a = Fake("Alpha") { Result.success(SearchResult(items = emptyList())) }
        val b = Fake("Bravo") { Result.success(answer("bravo")) }
        val outcome = run(listOf(a.candidate, b.candidate)).getOrThrow()
        assertEquals("Alpha", outcome.answeredBy)
        assertTrue(outcome.result.items.isEmpty())
        assertTrue(b.calls.isEmpty())
    }

    @Test
    fun `cache hit short-circuits the provider entirely`() {
        val cache = SearchResultCache(ttlMillis = 60_000L, maxEntries = 8)
        val aId = Uuid.random()
        val bId = Uuid.random()
        val a = Fake("Alpha", aId) { Result.failure(SearchRateLimitedException("blocked")) }
        val b = Fake("Bravo", bId) { Result.success(answer("bravo")) }
        cache.put(
            SearchResultCache.cacheKeyFor(bId, common.resultSize, params, b.candidate.options.hashCode()),
            answer("cached"),
        )
        val outcome = run(listOf(a.candidate, b.candidate), cache = cache).getOrThrow()
        assertEquals("Bravo", outcome.answeredBy)
        assertEquals("cached", outcome.result.items.single().title)
        assertTrue("cache hit must not call the provider", b.calls.isEmpty())
        assertEquals(listOf("Alpha"), a.calls)
    }

    @Test
    fun `order is primary first then configured list order`() {
        val a = Fake("Alpha") { Result.failure(SearchRateLimitedException("x")) }
        val b = Fake("Bravo") { Result.success(answer("bravo")) }
        val c = Fake("Charlie") { Result.failure(SearchRateLimitedException("y")) }
        val outcome = run(listOf(a.candidate, b.candidate, c.candidate), primaryIndex = 2).getOrThrow()
        assertEquals("Bravo", outcome.answeredBy)
        assertEquals(listOf("Charlie", "Alpha", "Bravo"), c.calls + a.calls + b.calls)
    }

    @Test
    fun `primary index is clamped into range`() {
        val a = Fake("Alpha") { Result.success(answer("alpha")) }
        val b = Fake("Bravo") { Result.success(answer("bravo")) }
        val outcome = run(listOf(a.candidate, b.candidate), primaryIndex = 9).getOrThrow()
        assertEquals("Bravo", outcome.answeredBy)
    }

    @Test
    fun `retrievedAt is stamped at fetch time and stored with the cache entry`() {
        val cache = SearchResultCache(ttlMillis = 60_000L, maxEntries = 8)
        val aId = Uuid.random()
        val a = Fake("Alpha", aId) { Result.success(answer("alpha")) }
        val outcome = run(listOf(a.candidate), cache = cache).getOrThrow()
        assertNotNull(outcome.result.retrievedAt)
        val stored = cache.get(SearchResultCache.cacheKeyFor(aId, common.resultSize, params, a.candidate.options.hashCode()))
        assertEquals(outcome.result.retrievedAt, stored?.retrievedAt)
    }

    @Test
    fun `empty candidates fail cleanly`() {
        val result = run(emptyList())
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("No search providers"))
    }

    @Test
    fun `per-status engine failures cascade or stop per classification`() {
        // deep-10 09-F1 - engines now throw SearchRetryableException for provider-side
        // statuses (cascade) and IllegalStateException for client-side ones (stop).
        val rateLimited = Fake("Alpha") {
            Result.failure(runCatching { searchResponseFailed(429, "Alpha refused #429") }.exceptionOrNull()!!)
        }
        val ok = Fake("Bravo") { Result.success(answer("bravo")) }
        val outcome = run(listOf(rateLimited.candidate, ok.candidate)).getOrThrow()
        assertEquals("Bravo", outcome.answeredBy)
        assertEquals(listOf("Alpha: unavailable"), outcome.failedAttempts)

        val badInput = Fake("Charlie") {
            Result.failure(runCatching { searchResponseFailed(422, "Charlie refused #422") }.exceptionOrNull()!!)
        }
        val never = Fake("Delta") { Result.success(answer("delta")) }
        val failure = run(listOf(badInput.candidate, never.candidate))
        assertTrue(failure.isFailure)
        assertTrue(never.calls.isEmpty())
    }

    @Test
    fun `a hung candidate is abandoned at the chain deadline and the chain cascades`() = runBlocking {
        // deep-10 09-F2 - the chain backstop must free the turn even when a candidate never
        // returns on its own. 100 ms test deadline vs a 10 s sleep: the timeout is what ends it.
        val hung = SearchChainCandidate(
            options = SearchServiceOptions.DuckDuckGoOptions(id = Uuid.random()),
            displayName = "Hung",
        ) { _, _ ->
            delay(10_000)
            Result.success(answer("late"))
        }
        val ok = Fake("Bravo") { Result.success(answer("bravo")) }
        val outcome = runSearchChain(
            candidates = listOf(hung, ok.candidate),
            primaryIndex = 0,
            params = params,
            commonOptions = common,
            perCandidateTimeoutMs = 100,
        ).getOrThrow()
        assertEquals("Bravo", outcome.answeredBy)
        assertEquals(listOf("Hung: timed out"), outcome.failedAttempts)
    }
}

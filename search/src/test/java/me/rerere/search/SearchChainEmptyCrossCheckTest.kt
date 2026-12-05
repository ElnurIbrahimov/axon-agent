package me.rerere.search

import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M50 - research's empty-primary cross-check (opt-in; default behavior intact). */
class SearchChainEmptyCrossCheckTest {

    private val params = buildJsonObject { put("query", "kotlin coroutines") }
    private val common = SearchCommonOptions()

    private fun answer(title: String) = SearchResult(
        items = listOf(
            SearchResult.SearchResultItem(title = title, url = "https://e.com/$title", text = "snippet"),
        ),
    )

    private fun candidate(label: String, behavior: () -> Result<SearchResult>) = SearchChainCandidate(
        options = SearchServiceOptions.DuckDuckGoOptions(id = Uuid.random()),
        displayName = label,
    ) { _, _ -> behavior() }

    @Test
    fun `empty primary is cross-checked when asked`() = runBlocking {
        val empty = candidate("Empty") { Result.success(SearchResult(items = emptyList())) }
        val full = candidate("Full") { Result.success(answer("full")) }
        val outcome = runSearchChain(
            listOf(empty, full),
            primaryIndex = 0,
            params = params,
            commonOptions = common,
            crossCheckEmptyPrimary = true,
        ).getOrThrow()
        assertEquals("Full", outcome.answeredBy)
        assertTrue(outcome.failedAttempts.any { it.contains("cross-checked") })
    }

    @Test
    fun `both empty returns the first empty honestly`() = runBlocking {
        val emptyA = candidate("EmptyA") { Result.success(SearchResult(items = emptyList())) }
        val emptyB = candidate("EmptyB") { Result.success(SearchResult(items = emptyList())) }
        val outcome = runSearchChain(
            listOf(emptyA, emptyB),
            primaryIndex = 0,
            params = params,
            commonOptions = common,
            crossCheckEmptyPrimary = true,
        ).getOrThrow()
        assertEquals("EmptyA", outcome.answeredBy)
        assertTrue(outcome.result.items.isEmpty())
    }

    @Test
    fun `without the flag an empty primary still stops the chain`() = runBlocking {
        var laterCalls = 0
        val empty = candidate("Empty") { Result.success(SearchResult(items = emptyList())) }
        val full = candidate("Full") {
            laterCalls += 1
            Result.success(answer("full"))
        }
        val outcome = runSearchChain(listOf(empty, full), 0, params, common).getOrThrow()
        assertEquals("Empty", outcome.answeredBy)
        assertEquals(0, laterCalls)
    }
}

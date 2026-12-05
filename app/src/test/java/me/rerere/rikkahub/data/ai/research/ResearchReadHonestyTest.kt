package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A run where no page could be opened (paywalls, bot walls, fetching switched off) wrote its
 * report from search snippets and still said "succeeded"; the report's citations looked the
 * same whether the page behind them was read or not.
 */
class ResearchReadHonestyTest {

    private val settings = Settings()

    private fun source(id: String, domain: String) =
        ResearchSource(id = id, title = "S $id", url = "https://$domain/page", domain = domain, text = "snippet $id")

    private fun engine(sources: List<ResearchSource>, read: suspend (ResearchSource) -> ResearchSource, report: String) =
        DeepResearchEngine(
            complete = { _, prompt, _, _ ->
                when {
                    prompt.contains("planning web research") -> """["q1"]"""
                    prompt.contains("cited research report") -> report
                    prompt.contains("sufficient to answer") -> "NONE"
                    else -> null
                }
            },
            search = { _, _, _ -> sources },
            read = read,
        )

    @Test
    fun `a report built only on search snippets is partial, not succeeded`() = runBlocking {
        val result = engine(
            sources = listOf(source("s1", "a.com")),
            read = { it.copy(readError = "http_403") },
            report = "Claim [citation,a.com](s1)",
        ).run(settings, "question")

        assertEquals(ResearchResult.STATUS_PARTIAL, result.status)
        assertEquals("no_page_read", result.error)
        assertTrue(result.reportMd, result.reportMd.contains("Not opened: a.com"))
    }

    @Test
    fun `cited sources that were not opened are named in the report`() = runBlocking {
        val result = engine(
            sources = listOf(source("s1", "a.com"), source("s2", "b.com")),
            read = { if (it.id == "s1") it.copy(text = "full page s1") else it.copy(readError = "timeout") },
            report = "One [citation,a.com](s1). Two [citation,b.com](s2).",
        ).run(settings, "question")

        assertEquals(ResearchResult.STATUS_SUCCEEDED, result.status)
        val note = result.reportMd.substringAfter("Not opened:", "")
        assertTrue(result.reportMd, note.contains("b.com"))
        assertFalse(result.reportMd, note.contains("a.com"))
    }
}

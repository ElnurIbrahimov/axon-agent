package me.rerere.rikkahub.data.ai.research

import java.time.LocalDate
import me.rerere.rikkahub.service.watchShouldNotify
import me.rerere.search.SearchResult.SearchResultItem
import me.rerere.search.SearchServiceOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Latest" questions and living reports: the date filter must hold when a second engine answers,
 * a watched question's re-run looks only at the time since its last report, and the owner is told
 * only when a finished run found something new.
 */
class ResearchFreshnessTest {

    private val ddg = SearchServiceOptions.DuckDuckGoOptions()
    private val bing = SearchServiceOptions.BingLocalOptions()
    private val yahoo = SearchServiceOptions.YahooLocalOptions()
    private val wiki = SearchServiceOptions.WikipediaOptions()

    @Test
    fun `a time-sensitive search takes a second engine that applies the date filter`() {
        val services = listOf(ddg, bing, yahoo, wiki)
        assertEquals(bing, researchSecondEngine(services, selected = 0, recency = "week"))
        // Without a window Yahoo stays the second engine.
        assertEquals(yahoo, researchSecondEngine(services, selected = 0))
        // Bing has no year bucket and Yahoo none at all: Yahoo then, its hits filtered by date.
        assertEquals(yahoo, researchSecondEngine(services, selected = 0, recency = "year"))
    }

    @Test
    fun `an engine that ignores the filter keeps only hits dated inside the window`() {
        val now = java.time.Instant.parse("2026-11-22T12:00:00Z").toEpochMilli()
        val items = listOf(
            SearchResultItem(title = "fresh", url = "https://a.example/1", text = "", publishedDate = "2026-11-20"),
            SearchResultItem(title = "old", url = "https://a.example/2", text = "", publishedDate = "2026-10-01"),
            SearchResultItem(title = "undated", url = "https://a.example/3", text = ""),
        )
        assertEquals(listOf("fresh"), withinRecency(items, "week", now).map { it.title })
        assertEquals(listOf("fresh", "old"), withinRecency(items, "year", now).map { it.title })
        assertEquals(items, withinRecency(items, null, now))
    }

    @Test
    fun `a watched re-run searches the time since its last report`() {
        val today = LocalDate.parse("2026-11-22")
        assertEquals("week", windowSince("2026-11-15", today))
        assertEquals("month", windowSince("2026-11-13", today))
        assertEquals("day", windowSince("2026-11-22", today))
        assertNull(windowSince(null, today))
        assertNull(windowSince("2025-01-01", today))
        assertNull(windowSince("not a date", today))
    }

    @Test
    fun `no change in any wording or language is no change`() {
        fun report(section: String) = "## Answer\nx [citation,a.example](s1)\n\n## What changed since 2026-11-15\n$section\n\n## Claim map\n- y [citation,b.example](s2)"
        assertEquals(false, reportChanged(report("Существенных изменений нет.")))
        assertEquals(false, reportChanged(report("Heç bir əhəmiyyətli dəyişiklik yoxdur.")))
        assertEquals(false, reportChanged(report("Nothing material has changed since then.")))
        assertEquals(true, reportChanged(report("Цена упала до 140 долларов [citation,c.example](s3).")))
    }

    @Test
    fun `only a finished run that found something new notifies`() {
        val changed = "## Answer\nx\n\n## What changed since 2026-11-15\nPrices fell again [citation,c.example](s3)."
        val unchanged = "## Answer\nx\n\n## What changed since 2026-11-15\nNo material change."
        fun result(status: String, md: String) = ResearchResult(status = status, reportMd = md, sources = emptyList())

        assertTrue(watchShouldNotify(result(ResearchResult.STATUS_SUCCEEDED, changed)))
        assertFalse(watchShouldNotify(result(ResearchResult.STATUS_SUCCEEDED, unchanged)))
        assertFalse("a run cut short is not news", watchShouldNotify(result(ResearchResult.STATUS_PARTIAL, "Partial: sources so far")))
        assertFalse(watchShouldNotify(result(ResearchResult.STATUS_FAILED, "")))
        // The first report of a question has nothing to compare with: the owner hears of it.
        assertTrue(watchShouldNotify(result(ResearchResult.STATUS_SUCCEEDED, "## Answer\nx")))
    }
}

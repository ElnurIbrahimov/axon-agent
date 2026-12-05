package me.rerere.rikkahub.data.ai.research

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-23 4.5 / 4.6 / 4.7 - three ways a research report overstated its evidence.
 *
 * 4.5: two URLs that fetch the same page counted as two sources.
 * 4.6: the source list handed to the model is numbered (`[1] id=…`), so it cites `[1]` in prose -
 *      and only `[citation,domain](id)` was ever repaired. A bare `[n]` survived unvalidated.
 * 4.7: the engine applies a recency filter inferred from the question, and the synthesis prompt
 *      never said so, so a report over a filtered corpus read as complete coverage.
 */
class ResearchCitationHonestyTest {

    @Test
    fun `http and https forms of one page share a key`() {
        assertEquals(
            canonicalUrlKey("https://example.com/a"),
            canonicalUrlKey("http://example.com/a"),
        )
    }

    @Test
    fun `www and bare host share a key`() {
        assertEquals(
            canonicalUrlKey("https://example.com/a"),
            canonicalUrlKey("https://www.example.com/a"),
        )
    }

    @Test
    fun `different paths stay distinct`() {
        assertFalse(
            canonicalUrlKey("https://example.com/a") == canonicalUrlKey("https://example.com/b"),
        )
    }

    @Test
    fun `path case stays significant`() {
        // deep-10 D6-09 kept this on purpose: /Docs and /docs are different pages.
        assertFalse(
            canonicalUrlKey("https://example.com/Docs") == canonicalUrlKey("https://example.com/docs"),
        )
    }

    @Test
    fun `tracking parameters are still stripped`() {
        assertEquals(
            canonicalUrlKey("https://example.com/a"),
            canonicalUrlKey("https://example.com/a?utm_source=x"),
        )
    }

    @Test
    fun `a bare bracket citation resolves to the numbered source`() {
        val report = "Claim one [1] and claim two [2]."
        val sources = listOf(source("s1", "https://a.com/1"), source("s2", "https://b.com/2"))
        val repaired = engine().validateReportCitations(report, sources)

        assertTrue("the first marker becomes a real citation", repaired.contains("(s1)"))
        assertTrue("the second marker becomes a real citation", repaired.contains("(s2)"))
    }

    @Test
    fun `an out-of-range bracket citation is removed, not left dangling`() {
        val report = "Claim [7]."
        val sources = listOf(source("s1", "https://a.com/1"))
        val repaired = engine().validateReportCitations(report, sources)

        assertFalse("a marker with no source implies evidence that does not exist", repaired.contains("[7]"))
    }

    @Test
    fun `an ordinary markdown link is not turned into a citation`() {
        val report = "See [the docs](https://example.com/docs)."
        val repaired = engine().validateReportCitations(report, listOf(source("s1", "https://a.com/1")))
        // The sanitizer demotes non-citation remote links to plain text (a phishing surface a
        // report does not need), so the URL is not expected to survive - what must not happen is
        // the link being rewritten into a bogus citation.
        assertFalse(
            "a markdown link must not become a citation",
            repaired.contains("[citation,") || repaired.contains("(s1)"),
        )
    }

    @Test
    fun `an active recency filter is disclosed to the model`() {
        val prompt = engine().synthesisPrompt(
            question = "latest news",
            sources = listOf(source("s1", "https://a.com/1").copy(text = "t")),
            today = "2026-10-23",
            recency = "week",
            // audit-2026-10-25 0.7 - disclosure now requires the chain to actually apply it.
            recencyApplied = true,
        )
        assertTrue(
            "the prompt must say the corpus was filtered",
            prompt.contains("Recency filter") && prompt.contains("week"),
        )
        assertTrue("and must forbid presenting it as complete", prompt.contains("complete view"))
    }

    @Test
    fun `no recency filter means no disclosure`() {
        val prompt = engine().synthesisPrompt(
            question = "evergreen question",
            sources = listOf(source("s1", "https://a.com/1").copy(text = "t")),
            today = "2026-10-23",
        )
        assertFalse(prompt.contains("Recency filter"))
    }

    private fun source(id: String, url: String) = ResearchSource(
        id = id,
        title = "S $id",
        url = url,
        domain = url.substringAfter("://").substringBefore('/'),
        text = "body",
    )

    private fun engine() = DeepResearchEngine(
        complete = { _, _, _, _ -> null },
        search = { _, _, _ -> emptyList() },
        read = { it },
        totalBudgetMs = DeepResearchEngine.DEFAULT_TOTAL_BUDGET_MS,
        completeWithModel = null,
        minGapBudgetMs = DeepResearchEngine.MIN_GAP_BUDGET_MS,
        minFinalSynthBudgetMs = DeepResearchEngine.MIN_FINAL_SYNTH_BUDGET_MS,
    )
}

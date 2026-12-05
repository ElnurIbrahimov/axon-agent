package me.rerere.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Speed round - DDG region pin (`kl`) + the lite-endpoint fallback surface: URL shapes,
 * lite SERP parsing (same result-link/result-snippet family, separate markup tree) and
 * classification over the lite parser.
 */
class DuckDuckGoLiteFallbackTest {
    @Test
    fun `region pins the kl parameter only when set`() {
        val bare = buildDdgUrl("q", null)
        assertFalse("legacy url untouched", bare.contains("kl="))

        val pinned = buildDdgUrl("q", null, "az-en")
        assertTrue(pinned.contains("&kl=az-en"))

        val withBoth = buildDdgUrl("q", "week", "us-en")
        assertTrue(withBoth.contains("&df=w"))
        assertTrue(withBoth.contains("&kl=us-en"))

        val lite = buildDdgLiteUrl("q", null, "az-en")
        assertTrue(lite.startsWith("https://lite.duckduckgo.com/lite/?q=q"))
        assertTrue(lite.contains("&kl=az-en"))
    }

    @Test
    fun `lite serp parses anchors with same-row or next-row snippet`() {
        val html = """
            <html><body><table>
            <tr><td><a rel="nofollow" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fone" class="result-link">First Result</a><td class="result-snippet">Snippet one.</td></tr>
            <tr><td><a rel="nofollow" href="https://direct.example/two" class="result-link">Second Result</a></td></tr>
            <tr><td class="result-snippet">Snippet two.</td></tr>
            </table></body></html>
        """.trimIndent()

        val items = DuckDuckGoSearchService.parseLiteResults(html, 10)

        assertEquals(2, items.size)
        assertEquals("First Result", items[0].title)
        assertEquals("https://example.com/one", items[0].url)
        assertEquals("Snippet one.", items[0].text)
        assertEquals("Second Result", items[1].title)
        assertEquals("https://direct.example/two", items[1].url)
        assertEquals("Snippet two.", items[1].text)
    }

    @Test
    fun `classification works over the lite parser`() {
        val withResults = classifyDdgResponse(
            httpStatus = 200,
            html = """<table><tr><td><a class="result-link" href="https://x.example/a">T</a></td></tr></table>""",
            limit = 5,
            parse = DuckDuckGoSearchService::parseLiteResults,
        )
        assertTrue(withResults is DdgOutcome.Results)

        val empty = classifyDdgResponse(
            httpStatus = 200,
            // Ten-lens 2026-10-11 L3-05 - emptiness is container-based now: the bare phrase
            // (also present in embedded JS) no longer classifies Empty; the container does.
            html = "<html><div class=\"no-results\">No results.</div></html>",
            limit = 5,
            parse = DuckDuckGoSearchService::parseLiteResults,
        )
        assertTrue(empty is DdgOutcome.Empty)

        val blocked = classifyDdgResponse(
            httpStatus = 202,
            html = "<html>anomaly-modal</html>",
            limit = 5,
            parse = DuckDuckGoSearchService::parseLiteResults,
        )
        assertTrue(blocked is DdgOutcome.Blocked)
    }
}

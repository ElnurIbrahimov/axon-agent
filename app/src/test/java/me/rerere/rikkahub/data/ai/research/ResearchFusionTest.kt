package me.rerere.rikkahub.data.ai.research

import me.rerere.search.SearchResult.SearchResultItem
import me.rerere.search.SearchServiceOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Research upgrade R2.1 - two engines per research query, fused by rank. */
class ResearchFusionTest {

    private fun item(url: String, text: String = "", date: String? = null) =
        SearchResultItem(title = url, url = url, text = text, publishedDate = date)

    @Test
    fun `a page both engines found rises to the top`() {
        val fused = fuseSearchItems(
            listOf(item("https://a.example/1"), item("https://b.example/2"), item("https://c.example/3")),
            listOf(item("https://c.example/3"), item("https://d.example/4")),
        )
        assertEquals("https://c.example/3", fused.first().url)
        assertEquals(4, fused.size)
    }

    @Test
    fun `duplicates keep the longer snippet and any date`() {
        val fused = fuseSearchItems(
            listOf(item("https://a.example/x", text = "short")),
            listOf(item("http://www.a.example/x/", text = "a much longer snippet", date = "2026-01-02")),
        )
        assertEquals(1, fused.size)
        assertEquals("https://a.example/x", fused.single().url)
        assertEquals("a much longer snippet", fused.single().text)
        assertEquals("2026-01-02", fused.single().publishedDate)
    }

    @Test
    fun `one empty arm passes the other through unchanged`() {
        val only = listOf(item("https://a.example/1"), item("https://b.example/2"))
        assertEquals(only, fuseSearchItems(only, emptyList()))
        assertEquals(only, fuseSearchItems(emptyList(), only))
    }

    @Test
    fun `the second engine comes from the user's list and prefers Yahoo`() {
        val ddg = SearchServiceOptions.DuckDuckGoOptions()
        val bing = SearchServiceOptions.BingLocalOptions()
        val yahoo = SearchServiceOptions.YahooLocalOptions()
        val wiki = SearchServiceOptions.WikipediaOptions()
        assertEquals(yahoo, researchSecondEngine(listOf(ddg, bing, wiki, yahoo), selected = 0))
        assertEquals(bing, researchSecondEngine(listOf(ddg, wiki, bing), selected = 0))
        assertEquals(ddg, researchSecondEngine(listOf(ddg, wiki, yahoo), selected = 2))
    }

    @Test
    fun `no second engine when the list has nothing else general`() {
        assertNull(researchSecondEngine(listOf(SearchServiceOptions.DuckDuckGoOptions(), SearchServiceOptions.WikipediaOptions()), selected = 0))
        assertNull(researchSecondEngine(emptyList(), selected = 0))
        assertTrue(researchSecondEngine(listOf(SearchServiceOptions.DuckDuckGoOptions(), SearchServiceOptions.DuckDuckGoOptions()), selected = 0) == null)
    }

    @Test
    fun `with only paid engines left there is no second engine`() {
        // The second engine answers every search and research sub-query: it must cost nothing.
        val ddg = SearchServiceOptions.DuckDuckGoOptions()
        val exa = SearchServiceOptions.ExaOptions()
        val tavily = SearchServiceOptions.TavilyOptions()
        val searxng = SearchServiceOptions.SearXNGOptions()
        assertNull(researchSecondEngine(listOf(ddg, exa, tavily, SearchServiceOptions.WikipediaOptions()), selected = 0))
        assertNull(researchSecondEngine(listOf(ddg, exa), selected = 0, recency = "week"))
        assertNull(researchSecondEngine(listOf(exa, tavily), selected = 0))
        assertEquals(searxng, researchSecondEngine(listOf(ddg, exa, searxng), selected = 0))
        assertEquals(ddg, researchSecondEngine(listOf(exa, tavily, ddg), selected = 0))
    }
}

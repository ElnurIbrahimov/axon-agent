package me.rerere.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Free-search follow-up - the one-time free-stack transform: append the keyless resilient
 * arms (Bing, Wikipedia) and pin the DDG region, without disturbing anything the owner
 * configured. Idempotent by design (the device migration runs it once, but the transform
 * must be safe to re-derive from any state).
 */
class DefaultSearchStackTest {

    @Test
    fun `appends keyless arms and pins the ddg region`() {
        val out = withFreeSearchStack(
            listOf(SearchServiceOptions.DuckDuckGoOptions()),
            ddgRegion = "az-en",
            wikipediaLanguage = "az",
        )
        assertEquals(4, out.size)
        assertTrue(out[0] is SearchServiceOptions.DuckDuckGoOptions)
        assertEquals("az-en", (out[0] as SearchServiceOptions.DuckDuckGoOptions).region)
        assertTrue(out[1] is SearchServiceOptions.BingLocalOptions)
        assertTrue(out[2] is SearchServiceOptions.YahooLocalOptions)
        assertTrue(out[3] is SearchServiceOptions.WikipediaOptions)
        assertEquals("az", (out[3] as SearchServiceOptions.WikipediaOptions).language)
    }

    @Test
    fun `is idempotent - no duplicates, no reordering`() {
        val once = withFreeSearchStack(listOf(SearchServiceOptions.DuckDuckGoOptions()))
        val twice = withFreeSearchStack(once)
        assertEquals(once.size, twice.size)
        assertEquals(once.map { it::class }, twice.map { it::class })
    }

    @Test
    fun `respects explicit choices and preserves every configured service`() {
        val pinned = SearchServiceOptions.DuckDuckGoOptions(region = "us-en")
        val bing = SearchServiceOptions.BingLocalOptions()
        val wiki = SearchServiceOptions.WikipediaOptions(language = "en")
        val keyed = SearchServiceOptions.TavilyOptions()
        val out = withFreeSearchStack(listOf(pinned, bing, wiki, keyed))
        assertEquals(5, out.size)
        assertEquals("us-en", (out[0] as SearchServiceOptions.DuckDuckGoOptions).region)
        assertEquals("en", (out[2] as SearchServiceOptions.WikipediaOptions).language)
        assertTrue(out[3] is SearchServiceOptions.TavilyOptions)
        assertTrue("a missing keyless arm is appended last", out[4] is SearchServiceOptions.YahooLocalOptions)
    }

    @Test
    fun `an empty list becomes the full free stack`() {
        // dig 04 F9 - DDG is part of the stack now.
        val out = withFreeSearchStack(emptyList())
        assertEquals(4, out.size)
        assertTrue(out[0] is SearchServiceOptions.DuckDuckGoOptions)
        assertTrue(out[1] is SearchServiceOptions.BingLocalOptions)
        assertTrue(out[2] is SearchServiceOptions.YahooLocalOptions)
        assertTrue(out[3] is SearchServiceOptions.WikipediaOptions)
    }

    @Test
    fun `free-stack defaults follow the device locale`() {
        val original = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale("az", "AZ"))
            assertEquals("az-az", defaultDdgRegion())
            assertEquals("az", defaultWikipediaLanguage())
            java.util.Locale.setDefault(java.util.Locale("en", "US"))
            assertEquals("us-en", defaultDdgRegion())
            assertEquals("en", defaultWikipediaLanguage())
        } finally {
            java.util.Locale.setDefault(original)
        }
    }
}

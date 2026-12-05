package me.rerere.search

import me.rerere.ai.core.InputSchema
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Free-search round (Phase D) pins: the DuckDuckGo recency parameter maps onto the `df`
 * codes (verified live 2026-09-30 - `df=w` serves a normal SERP), and any absent or
 * unrecognised value keeps the URL byte-identical to the legacy form.
 */
class DuckDuckGoFreshnessTest {

    @Test
    fun `schema exposes optional recency`() {
        val schema = DuckDuckGoSearchService.parameters(SearchServiceOptions.DuckDuckGoOptions()) as InputSchema.Obj
        assertEquals(listOf("query"), schema.required)
        assertTrue(schema.properties.containsKey("recency"))
    }

    @Test
    fun `recency maps onto df codes`() {
        assertEquals("https://html.duckduckgo.com/html/?q=test&df=d", buildDdgUrl("test", "day"))
        assertEquals("https://html.duckduckgo.com/html/?q=test&df=w", buildDdgUrl("test", "week"))
        assertEquals("https://html.duckduckgo.com/html/?q=test&df=m", buildDdgUrl("test", "month"))
        assertEquals("https://html.duckduckgo.com/html/?q=test&df=y", buildDdgUrl("test", "year"))
    }

    @Test
    fun `absent or unrecognised recency keeps the legacy url`() {
        assertEquals("https://html.duckduckgo.com/html/?q=test", buildDdgUrl("test", null))
        assertEquals("https://html.duckduckgo.com/html/?q=test", buildDdgUrl("test", "any"))
        assertEquals("https://html.duckduckgo.com/html/?q=test", buildDdgUrl("test", "sometimes"))
    }

    @Test
    fun `query is url-encoded`() {
        assertEquals("https://html.duckduckgo.com/html/?q=a+b%26c", buildDdgUrl("a b&c", null))
    }
}

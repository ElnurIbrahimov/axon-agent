package me.rerere.search

import me.rerere.ai.core.InputSchema
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Free-search round (Phase D) pins: the Bing recency parameter maps onto the age filters
 * (ex1:"ez1|ez2|ez3" = day/week/month, verified live 2026-09-30 - the result count
 * collapses from 125,000 (month) to 2,230 (day) as the window narrows), "year" is
 * deliberately ignored (the endpoint does not honor ez5), and unknown values keep the
 * legacy URL byte-identical.
 */
class BingFreshnessTest {

    @Test
    fun `schema exposes optional recency`() {
        val schema = BingSearchService.parameters(SearchServiceOptions.BingLocalOptions()) as InputSchema.Obj
        assertEquals(listOf("query"), schema.required)
        assertTrue(schema.properties.containsKey("recency"))
    }

    @Test
    fun `recency maps onto bing age filters`() {
        assertEquals(
            "https://www.bing.com/search?q=news&filters=ex1%3a%22ez1%22",
            buildBingUrl("news", "day"),
        )
        assertEquals(
            "https://www.bing.com/search?q=news&filters=ex1%3a%22ez2%22",
            buildBingUrl("news", "week"),
        )
        assertEquals(
            "https://www.bing.com/search?q=news&filters=ex1%3a%22ez3%22",
            buildBingUrl("news", "month"),
        )
    }

    @Test
    fun `year and unknown values are ignored`() {
        assertEquals("https://www.bing.com/search?q=news", buildBingUrl("news", "year"))
        assertEquals("https://www.bing.com/search?q=news", buildBingUrl("news", null))
        assertEquals("https://www.bing.com/search?q=news", buildBingUrl("news", "any"))
    }
}

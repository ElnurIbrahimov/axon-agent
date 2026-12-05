package me.rerere.rikkahub.ui.pages.setting

import me.rerere.search.SearchServiceOptions
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

/** The Search page can now pick which engine is tried first; before, only the composer could. */
class SearchPrimaryPickTest {

    private val duck = SearchServiceOptions.DuckDuckGoOptions()
    private val bing = SearchServiceOptions.BingLocalOptions()
    private val wiki = SearchServiceOptions.WikipediaOptions()
    private val services = listOf(duck, bing, wiki)

    @Test
    fun `picking an engine makes its index the primary`() {
        assertEquals(2, primaryIndexFor(services, wiki.id, current = 0))
        assertEquals(1, primaryIndexFor(services, bing.id, current = 2))
    }

    @Test
    fun `an engine that is gone leaves the primary where it was`() {
        assertEquals(1, primaryIndexFor(services, Uuid.random(), current = 1))
    }
}

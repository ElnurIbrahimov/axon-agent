package me.rerere.rikkahub.ui.pages.setting

import me.rerere.search.SearchServiceOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every search service the picker offers can be created without reflection. */
class SearchServiceFactoryTest {

    @Test
    fun `every listed search service type has a factory that builds that type`() {
        assertEquals(SearchServiceOptions.TYPES.keys, SearchServiceOptions.FACTORIES.keys)
        SearchServiceOptions.FACTORIES.forEach { (type, make) ->
            assertTrue("$type", type.isInstance(make()))
        }
    }
}

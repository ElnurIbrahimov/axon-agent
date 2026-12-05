package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecentParseCacheTest {

    @Test
    fun `a shown reply comes back from the cache`() {
        val cache = RecentParseCache<String>(maxChars = 100)
        cache.put("# title", "parsed")
        assertEquals("parsed", cache.get("# title"))
        assertNull(cache.get("other"))
    }

    @Test
    fun `the least recently used entries go first when the budget is exceeded`() {
        val cache = RecentParseCache<String>(maxChars = 10)
        cache.put("aaaa", "a")
        cache.put("bbbb", "b")
        cache.get("aaaa")
        cache.put("cccc", "c")
        assertEquals("a", cache.get("aaaa"))
        assertNull("eldest unused entry evicted", cache.get("bbbb"))
        assertEquals("c", cache.get("cccc"))
    }

    @Test
    fun `content larger than the whole budget is not cached`() {
        val cache = RecentParseCache<String>(maxChars = 5)
        cache.put("too long", "x")
        assertNull(cache.get("too long"))
    }
}

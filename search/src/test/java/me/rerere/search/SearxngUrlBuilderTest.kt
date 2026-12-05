package me.rerere.search

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Speed round - the SearXNG request URL builder: a blank configuration must stay
 * byte-identical to the legacy URL, and each optional field maps to its API parameter.
 */
class SearxngUrlBuilderTest {
    @Test
    fun `blank options keep the legacy url`() {
        val url = buildSearxngSearchUrl("https://s.example", "hello world", "", "").toHttpUrl()

        assertEquals("hello world", url.queryParameter("q"))
        assertEquals("json", url.queryParameter("format"))
        assertNull(url.queryParameter("engines"))
        assertNull(url.queryParameter("language"))
        assertNull(url.queryParameter("categories"))
        assertNull(url.queryParameter("time_range"))
        assertNull(url.queryParameter("safesearch"))
    }

    @Test
    fun `every optional field maps to its searxng parameter`() {
        val url = buildSearxngSearchUrl(
            baseUrl = "https://s.example/",
            query = "kotlin",
            engines = "google,brave",
            language = "en",
            categories = "news",
            timeRange = "day",
            safesearch = "1",
        ).toHttpUrl()

        assertEquals("kotlin", url.queryParameter("q"))
        assertEquals("google,brave", url.queryParameter("engines"))
        assertEquals("en", url.queryParameter("language"))
        assertEquals("news", url.queryParameter("categories"))
        assertEquals("day", url.queryParameter("time_range"))
        assertEquals("1", url.queryParameter("safesearch"))
    }

    @Test
    fun `query is url-encoded exactly once`() {
        // Decoding the built URL must round-trip the raw query untouched; double encoding
        // would surface as percent sequences after one decode.
        val raw = "a&b=c d"
        val url = buildSearxngSearchUrl("https://s.example", raw, "", "").toHttpUrl()
        assertEquals(raw, url.queryParameter("q"))
    }
}

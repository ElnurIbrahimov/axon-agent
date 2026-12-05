package me.rerere.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ops round - user domain rules: block exact/subdomains, boost-to-front, no-op empty. */
class ResultCurationTest {

    private fun item(url: String) = SearchResult.SearchResultItem(title = url, url = url, text = "")
    private fun result(vararg urls: String) = SearchResult(items = urls.map(::item))

    @Test
    fun `blocked domains drop exact and subdomain matches`() {
        val curated = result(
            "https://example.com/a",
            "https://blog.example.com/b",
            "https://other.com/c",
        ).applyDomainCuration(blocked = listOf("example.com"), boosted = emptyList())

        assertEquals(listOf("https://other.com/c"), curated.items.map { it.url })
    }

    @Test
    fun `boost moves matching domains to the front preserving relative order`() {
        val curated = result(
            "https://a.com/1",
            "https://docs.rust-lang.org/x",
            "https://b.com/2",
            "https://rust-lang.org/y",
        ).applyDomainCuration(blocked = emptyList(), boosted = listOf("rust-lang.org"))

        assertEquals(
            listOf(
                "https://docs.rust-lang.org/x",
                "https://rust-lang.org/y",
                "https://a.com/1",
                "https://b.com/2",
            ),
            curated.items.map { it.url },
        )
    }

    @Test
    fun `empty rules are a no-op`() {
        val original = result("https://a.com/1", "https://b.com/2")
        assertSame(original, original.applyDomainCuration(emptyList(), emptyList()))
    }

    @Test
    fun `normalizeDomain strips scheme and www and paths`() {
        assertEquals("example.com", normalizeDomain("HTTPS://WWW.Example.com/x?q=1"))
        assertEquals("sub.example.com", normalizeDomain("http://sub.example.com:8080/y"))
        assertEquals("example.com", normalizeDomain("https://example.com?q=1"))
        assertEquals("example.com", normalizeDomain("https://example.com#frag"))
        assertEquals(null, normalizeDomain("not-a-domain"))
        assertEquals(null, normalizeDomain("   "))
    }

    @Test
    fun `isDomainBlocked matches rules case-insensitively`() {
        assertTrue(isDomainBlocked("https://WWW.Example.COM/x", listOf("example.com")))
        assertTrue(isDomainBlocked("https://news.example.com", listOf("example.com")))
        assertFalse(isDomainBlocked("https://notexample.com", listOf("example.com")))
        assertFalse(isDomainBlocked("https://example.com", emptyList()))
    }
}

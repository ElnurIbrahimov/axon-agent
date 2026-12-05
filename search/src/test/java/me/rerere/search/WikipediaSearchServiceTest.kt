package me.rerere.search

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Speed round - the keyless Wikipedia engine: URL shapes for the MediaWiki search API
 * and the response parser (highlight markup stripped, titles mapped to article URLs).
 */
class WikipediaSearchServiceTest {
    @Test
    fun `search url carries the mediawiki api parameters`() {
        val url = buildWikipediaSearchUrl("en", "baku azerbaijan", 7).toHttpUrl()

        assertEquals("query", url.queryParameter("action"))
        assertEquals("search", url.queryParameter("list"))
        assertEquals("baku azerbaijan", url.queryParameter("srsearch"))
        assertEquals("7", url.queryParameter("srlimit"))
        assertEquals("json", url.queryParameter("format"))
    }

    @Test
    fun `language is sanitized to a hostname-safe edition code`() {
        assertEquals("en", sanitizeWikiLang(""))
        assertEquals("en", sanitizeWikiLang("   "))
        assertEquals("az", sanitizeWikiLang("AZ"))
        assertEquals("zh-yue", sanitizeWikiLang("zh-yue"))
        // Anything that could not be a language code must not reach the URL host.
        assertEquals("en", sanitizeWikiLang("evil.example.com"))
        assertEquals("en", sanitizeWikiLang("a/b"))
    }

    @Test
    fun `article urls underscore the title and keep parentheses`() {
        assertEquals("https://en.wikipedia.org/wiki/Baku", wikipediaPageUrl("en", "Baku"))
        assertEquals(
            "https://az.wikipedia.org/wiki/Bak%C4%B1",
            wikipediaPageUrl("az", "Bakı"),
        )
        assertEquals(
            "https://en.wikipedia.org/wiki/Baku_(city)",
            wikipediaPageUrl("en", "Baku (city)"),
        )
    }

    @Test
    fun `response parser strips highlight markup and honors the limit`() {
        val body = """
            {"batchcomplete":"","query":{"searchinfo":{"totalhits":2},"search":[
              {"title":"Baku","snippet":"<span class=\"searchmatch\">Baku</span> is the capital and largest city."},
              {"title":"Azerbaijan","snippet":"Country in the South Caucasus."}
            ]}}
        """.trimIndent()

        val result = parseWikipediaResponse(body, "en", 10)

        assertEquals(2, result.items.size)
        assertEquals("Baku", result.items[0].title)
        assertEquals("https://en.wikipedia.org/wiki/Baku", result.items[0].url)
        assertEquals("Baku is the capital and largest city.", result.items[0].text)
        assertEquals("Azerbaijan", result.items[1].title)

        assertEquals(1, parseWikipediaResponse(body, "en", 1).items.size)
    }

    @Test
    fun `malformed or empty bodies parse to an empty result`() {
        assertEquals(0, parseWikipediaResponse("{}", "en", 10).items.size)
        assertEquals(0, parseWikipediaResponse("""{"query":{}}""", "en", 10).items.size)
    }
}

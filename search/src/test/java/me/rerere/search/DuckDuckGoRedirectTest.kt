package me.rerere.search

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * deep-10 D6-16 - DuckDuckGo's `uddg` wrapper is percent-encoded, but it was decoded with
 * `URLDecoder` (a form decoder) which turns a literal `+` into a space. A search hit for
 * `?q=a+b` came back as `?q=a b`, i.e. a different URL.
 */
class DuckDuckGoRedirectTest {

    @Test
    fun `a literal plus in the target survives unwrapping`() {
        assertEquals(
            "https://example.com/search?q=a+b",
            DuckDuckGoSearchService.unwrapRedirect("//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fsearch%3Fq%3Da%2Bb"),
        )
    }

    @Test
    fun `percent escapes are decoded`() {
        assertEquals(
            "https://example.com/a b",
            DuckDuckGoSearchService.unwrapRedirect("//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fa%20b"),
        )
    }

    @Test
    fun `a non-http target is left wrapped`() {
        val wrapper = "//duckduckgo.com/l/?uddg=intent%3A%2F%2Ffoo"
        assertEquals(wrapper, DuckDuckGoSearchService.unwrapRedirect(wrapper))
    }

    @Test
    fun `an unencoded link passes through`() {
        assertEquals(
            "https://example.com/plain",
            DuckDuckGoSearchService.unwrapRedirect("https://example.com/plain"),
        )
    }
}

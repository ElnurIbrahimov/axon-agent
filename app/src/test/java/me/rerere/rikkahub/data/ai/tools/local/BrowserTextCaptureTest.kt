package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The before/after snapshot that every click, type and scroll takes for its diff pulled the
 * page's whole innerText across the JavaScript bridge, twice per action, and click_and_read's
 * fallback read the whole body before trimming it in Kotlin. A page with megabytes of text
 * cost that much memory on every action. The text is now cut inside the page.
 */
class BrowserTextCaptureTest {

    @Test
    fun `page text is cut inside the page at the requested size`() {
        val js = jsCapped("document.body.innerText", 1234)
        assertTrue(js, js.contains("document.body.innerText"))
        assertTrue(js, js.contains("substring(0,1234)"))
    }

    @Test
    fun `the diff snapshot has a bound`() {
        assertTrue(DIFF_SNAPSHOT_MAX_CHARS in 1..200_000)
    }
}

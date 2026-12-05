package me.rerere.rikkahub.browser

import me.rerere.rikkahub.data.ai.tools.local.BROWSER_SNAPSHOT_JS
import me.rerere.rikkahub.data.ai.tools.local.browserSnapshotJs
import me.rerere.rikkahub.data.ai.tools.local.numberedRefSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The agent clicks and types by the numbers browser_snapshot gives, not guessed selectors. */
class BrowserSnapshotTest {

    @Test
    fun `a number becomes the element's ref selector, anything else is kept`() {
        assertEquals("[data-axon-ref=\"12\"]", numberedRefSelector("12"))
        assertEquals("[data-axon-ref=\"12\"]", numberedRefSelector(" [12] "))
        assertEquals("#login", numberedRefSelector("#login"))
        assertEquals("button.primary", numberedRefSelector("button.primary"))
    }

    @Test
    fun `the snapshot numbers elements and lists no typed value`() {
        assertTrue(BROWSER_SNAPSHOT_JS.contains("data-axon-ref"))
        // Only a button's own value is a label; a field's typed text (a code, an email, a
        // revealed password) never is.
        assertTrue(BROWSER_SNAPSHOT_JS.contains("el.type === 'submit' || el.type === 'button' || el.type === 'reset'"))
    }

    @Test
    fun `the page text is listed only when asked, headings and frames always`() {
        assertTrue(browserSnapshotJs(true).contains("var withText = true;"))
        assertTrue(browserSnapshotJs(false).contains("var withText = false;"))
        assertTrue(!browserSnapshotJs(false).contains("__WITH_TEXT__"))
        assertTrue(BROWSER_SNAPSHOT_JS.contains("act + ',h1,h2,h3,iframe'"))
    }
}

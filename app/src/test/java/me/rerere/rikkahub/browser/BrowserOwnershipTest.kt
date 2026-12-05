package me.rerere.rikkahub.browser

import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The browser belongs to the chat that opened it.
 *
 * The read tools (get_text, screenshot, get_dom, …) used whatever page was open, whoever opened
 * it, needed no approval, and were allowed in unattended runs: a cron job steered by a search
 * result could read or screenshot the logged-in page another chat - or the user - had open.
 */
class BrowserOwnershipTest {

    @Test
    fun `a chat cannot use a page another chat opened`() {
        assertTrue(browserCallerRefused(owner = "chat-a", caller = "chat-b"))
    }

    @Test
    fun `the chat that opened the page can use it`() {
        assertFalse(browserCallerRefused(owner = "chat-a", caller = "chat-a"))
    }

    @Test
    fun `a caller with no chat cannot use a page a chat opened`() {
        assertTrue(browserCallerRefused(owner = "chat-a", caller = null))
    }

    @Test
    fun `a page the user opened is readable from the chat they are using`() {
        // No owner: the user opened it themselves (the in-browser assistant reads it).
        assertFalse(browserCallerRefused(owner = null, caller = "chat-b"))
    }

    @Test
    fun `no unattended run may read or move the browser`() {
        listOf(
            "browser_get_text", "browser_get_dom", "browser_get_links", "browser_screenshot",
            "browser_current_url", "browser_wait_for", "browser_back", "browser_forward",
        ).forEach { tool ->
            assertFalse("$tool must not run unattended", ToolApprovalDefaults.allowedUnattended(tool))
        }
    }
}

package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 D8-S1 - the in-app browser is a real browser sitting on the user's network: it can
 * reach the app's own web server, LAN devices and router admin pages. Opening a model-chosen
 * destination is the consent moment. The headless render session already refuses private
 * targets per request; the foreground browser is allowed to reach them, so the destination is
 * approved once per task instead.
 *
 * A public page must still not be able to steer the browser into a private host on its own
 * (browser_get_text would read the response back) - see PageNavigationGuardTest.
 */
class BrowserApprovalCoverageTest {

    @Test
    fun `browser_open asks in chat`() {
        assertTrue(
            "browser_open must be in ALWAYS_ASK",
            "browser_open" in ToolApprovalDefaults.ALWAYS_ASK,
        )
    }
}

package me.rerere.rikkahub.web.routes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A web token alone cannot approve a shell command or an SMS; the phone confirms it. */
class WebApprovalPhoneGateTest {

    @Test
    fun `approving a tool that could not run unattended needs the phone`() {
        assertTrue(webApprovalNeedsPhone(approved = true, answer = null, toolName = "termux_run_command"))
        assertTrue(webApprovalNeedsPhone(approved = true, answer = null, toolName = "send_sms"))
        assertTrue(webApprovalNeedsPhone(approved = true, answer = null, toolName = "tap"))
    }

    @Test
    fun `an approval with no visible pending tool is refused, not waved through`() {
        // An unhydrated session shows no pending tool; the old inline check then skipped the
        // phone tap and the approval went on to run the tool after hydrating.
        assertEquals(WebApprovalGate.NOT_PENDING, webApprovalGate(true, null, "once", pendingToolName = null))
        assertEquals(WebApprovalGate.NOT_PENDING, webApprovalGate(false, null, null, pendingToolName = null))
    }

    @Test
    fun `a pending shell command needs the phone, a chat grant is confirmed on its own path`() {
        assertEquals(WebApprovalGate.PHONE, webApprovalGate(true, null, "once", "termux_run_command"))
        assertEquals(WebApprovalGate.PHONE, webApprovalGate(true, null, null, "send_sms"))
        assertEquals(WebApprovalGate.PROCEED, webApprovalGate(true, null, "chat", "termux_run_command"))
        assertEquals(WebApprovalGate.PROCEED, webApprovalGate(false, null, "once", "termux_run_command"))
        assertEquals(WebApprovalGate.PROCEED, webApprovalGate(true, null, "once", "search_web"))
    }

    @Test
    fun `deny, answers and harmless reads stay frictionless`() {
        assertFalse(webApprovalNeedsPhone(approved = false, answer = null, toolName = "termux_run_command"))
        assertFalse(webApprovalNeedsPhone(approved = true, answer = "Paris", toolName = "ask_user"))
        assertFalse(webApprovalNeedsPhone(approved = true, answer = null, toolName = "search_web"))
    }
}

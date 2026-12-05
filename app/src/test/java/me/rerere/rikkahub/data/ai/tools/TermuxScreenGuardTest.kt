package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Taps and keystrokes into Termux are commands the approval card never shows; they are refused. */
class TermuxScreenGuardTest {

    @Test
    fun `Termux and its add-ons are recognised`() {
        assertTrue(TermuxScreenGuard.isTermux("com.termux"))
        assertTrue(TermuxScreenGuard.isTermux("com.termux.x11"))
    }

    @Test
    fun `other apps are not`() {
        assertFalse(TermuxScreenGuard.isTermux(null))
        assertFalse(TermuxScreenGuard.isTermux("com.termuxlike"))
        assertFalse(TermuxScreenGuard.isTermux("excp.rikkahub"))
    }

    @Test
    fun `the refusal points at the Termux tools`() {
        val refusal = TermuxScreenGuard.refusal()
        assertEquals("\"termux_screen_refused\"", refusal["error"].toString())
        assertTrue(refusal["recovery"].toString().contains("termux_run_command"))
    }
}

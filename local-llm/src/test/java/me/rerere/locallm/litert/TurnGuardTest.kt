package me.rerere.locallm.litert

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * After Stop the flow released the runtime lock while the native generation was still winding
 * down, and its late onDone rewrote the Conversation's warm-cache record (and telemetry) with the
 * cut-off turn, possibly while the next turn was already using it.
 */
class TurnGuardTest {

    @Test
    fun `a late callback after stop changes nothing`() {
        val guard = TurnGuard()
        val processed = mutableListOf("history")

        assertTrue("an unfinished turn is cancelled", guard.abandon())
        val ranDone = guard.finish { processed += "assistant turn" }
        val ranMessage = guard.ifLive { processed += "delta" }

        assertFalse(ranDone)
        assertNull(ranMessage)
        assertEquals(listOf("history"), processed)
    }

    @Test
    fun `a turn that finished is not cancelled when the collector leaves`() {
        val guard = TurnGuard()
        var done = false
        assertTrue(guard.finish { done = true })
        assertTrue(done)
        assertFalse("nothing left to cancel", guard.abandon())
    }
}

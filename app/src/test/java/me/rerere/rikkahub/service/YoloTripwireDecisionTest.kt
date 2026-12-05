package me.rerere.rikkahub.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** YOLO's tripwire in the auto-approval decision: it stops YOLO, never a headless run. */
class YoloTripwireDecisionTest {

    private fun decide(yolo: Boolean = true, headless: Boolean = false, tripwire: Boolean, chatGrant: Boolean = false) =
        shouldAutoApproveTool(
            toolName = "termux_run_command",
            yolo = yolo,
            headless = headless,
            allowListedForChat = chatGrant,
            alwaysAllowed = false,
            isWorkspaceTool = false,
            yoloTripwire = tripwire,
        )

    @Test
    fun `yolo asks when the tripwire fires`() {
        assertFalse(decide(tripwire = true))
    }

    @Test
    fun `yolo runs the call when it does not`() {
        assertTrue(decide(tripwire = false))
    }

    @Test
    fun `a headless run has no one to ask and is not stopped`() {
        assertTrue(decide(headless = true, tripwire = true))
    }

    @Test
    fun `the grants below yolo still decide when the caller leaves them live`() {
        assertTrue(decide(tripwire = true, chatGrant = true))
    }
}

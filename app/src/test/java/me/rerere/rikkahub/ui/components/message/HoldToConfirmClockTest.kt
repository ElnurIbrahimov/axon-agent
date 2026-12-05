package me.rerere.rikkahub.ui.components.message

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Hold to allow is timed by a clock, not by the fill animation: with "Remove animations" on, the
 * fill ends on its first frame, and a quick press used to approve a flagged shell call.
 */
class HoldToConfirmClockTest {

    @Test
    fun `with animations off a quick press does not allow`() = runTest {
        var confirmed = false
        // The fill finishing at once is what animator duration scale 0 does to a tween.
        val hold = launch { holdThenConfirm(holdMs = 1_000, animateFill = {}, onConfirm = { confirmed = true }) }
        advanceTimeBy(100)
        runCurrent()
        hold.cancel() // released after 100 ms
        advanceTimeBy(5_000)
        runCurrent()
        assertFalse(confirmed)
    }

    @Test
    fun `a full second of pressure allows even though the fill ended at once`() = runTest {
        var confirmed = false
        launch { holdThenConfirm(holdMs = 1_000, animateFill = {}, onConfirm = { confirmed = true }) }
        advanceTimeBy(999)
        runCurrent()
        assertFalse(confirmed)
        advanceTimeBy(2)
        runCurrent()
        assertTrue(confirmed)
    }
}

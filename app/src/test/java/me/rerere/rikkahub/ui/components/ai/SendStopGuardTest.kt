package me.rerere.rikkahub.ui.components.ai

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Send and Stop are one button. A double tap on Send stopped the reply it had just started, and
 * in an open edit during a reply the arrow beside Stop did nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SendStopGuardTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `stop ignores taps right after a send, then stops`() {
        assertEquals(PrimaryTap.IGNORE, primaryTapAction(loading = true, msSinceSend = 120L))
        assertEquals(PrimaryTap.IGNORE, primaryTapAction(loading = true, msSinceSend = STOP_AFTER_SEND_GUARD_MS - 1))
        assertEquals(PrimaryTap.STOP, primaryTapAction(loading = true, msSinceSend = STOP_AFTER_SEND_GUARD_MS))
        assertEquals(PrimaryTap.SEND, primaryTapAction(loading = false, msSinceSend = 0L))
    }

    @Test
    fun `a tap counts as what the button showed at touch-down`() {
        assertTrue(tapLandsAsDrawn(stopAtDown = false, stopNow = false))
        assertTrue(tapLandsAsDrawn(stopAtDown = true, stopNow = true))
        assertFalse("went down on Send, the reply started under the finger", tapLandsAsDrawn(stopAtDown = false, stopNow = true))
        assertFalse("went down on Stop, the reply ended under the finger", tapLandsAsDrawn(stopAtDown = true, stopNow = false))
        assertTrue("an accessibility click has no touch-down", tapLandsAsDrawn(stopAtDown = null, stopNow = true))
    }

    @Test
    fun `the arrow sends an open edit while a reply runs`() {
        assertEquals(ComposerArrow.SEND_EDIT, composerArrowAction(editing = true, room = false))
        assertEquals(ComposerArrow.SEND_EDIT, composerArrowAction(editing = true, room = true))
        assertEquals(ComposerArrow.STEER, composerArrowAction(editing = false, room = false))
        assertEquals(ComposerArrow.SEND, composerArrowAction(editing = false, room = true))
    }

    @Test
    fun `a double tap on Send does not stop the reply it started, a later tap does`() {
        val loading = mutableStateOf(false)
        var sends = 0
        var stops = 0
        compose.setContent {
            MaterialTheme {
                SendButton(
                    loading = loading.value,
                    empty = false,
                    // As the composer routes it: Stop while a reply runs, else Send (which starts one).
                    onClick = {
                        if (loading.value) {
                            stops++
                        } else {
                            sends++
                            loading.value = true
                        }
                    },
                    onLongClick = {},
                )
            }
        }
        val button = compose.onNodeWithTag("chat_send_button")
        // The clock moves only as the test says (idling would run the send/stop animations on).
        compose.mainClock.autoAdvance = false
        fun frames() {
            Snapshot.sendApplyNotifications()
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
        }

        button.performClick()
        frames()
        compose.onNodeWithContentDescription("Stop", useUnmergedTree = true).assertExists()
        compose.mainClock.advanceTimeBy(100)
        button.performClick() // the double tap's second tap, on Stop
        frames()
        assertEquals(1, sends)
        assertEquals(0, stops)

        compose.mainClock.advanceTimeBy(STOP_AFTER_SEND_GUARD_MS)
        button.performClick()
        frames()
        assertEquals(1, stops)
    }

    @Test
    fun `a tap on Stop right after the keyboard's Send does not stop the reply it started`() {
        // The guard knew only the button's own Send: after Enter on the keyboard, a tap on the
        // button (Stop by then) stopped the reply at once.
        val loading = mutableStateOf(false)
        val taps = SendTaps()
        var stops = 0
        compose.setContent {
            MaterialTheme {
                SendButton(loading = loading.value, empty = false, onClick = { if (loading.value) stops++ }, onLongClick = {}, taps = taps)
            }
        }
        val button = compose.onNodeWithTag("chat_send_button")
        compose.mainClock.autoAdvance = false
        fun frames() {
            Snapshot.sendApplyNotifications()
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
        }

        // The composer marks the keyboard's Send (on the clock touches are timed on), and the reply starts.
        taps.keyboardSend(loading = false, at = compose.mainClock.currentTime)
        loading.value = true
        frames()
        compose.onNodeWithContentDescription("Stop", useUnmergedTree = true).assertExists()
        compose.mainClock.advanceTimeBy(100)
        button.performClick()
        frames()
        assertEquals(0, stops)

        compose.mainClock.advanceTimeBy(STOP_AFTER_SEND_GUARD_MS)
        button.performClick()
        frames()
        assertEquals(1, stops)
    }

    @Test
    fun `only a keyboard Send that starts a reply arms the guard`() {
        val taps = SendTaps()
        // Queued (or sent into a task) while a reply runs: the button was Stop already, a Stop is meant.
        taps.keyboardSend(loading = true, at = 1_000)
        assertEquals(-1L, taps.sentAt)
        assertEquals(PrimaryTap.STOP, sendButtonTap(stopAtDown = true, stopNow = true, downAt = 1_100, sentAt = taps.sentAt))
        // Starting one: the tap that lands on the new Stop right after it is dropped.
        taps.keyboardSend(loading = false, at = 2_000)
        assertEquals(2_000L, taps.sentAt)
        assertEquals(PrimaryTap.IGNORE, sendButtonTap(stopAtDown = true, stopNow = true, downAt = 2_100, sentAt = taps.sentAt))
    }

    @Test
    fun `the button's tap decision`() {
        assertEquals(PrimaryTap.IGNORE, sendButtonTap(stopAtDown = true, stopNow = true, downAt = 1_150, sentAt = 1_000))
        assertEquals(PrimaryTap.STOP, sendButtonTap(stopAtDown = true, stopNow = true, downAt = 1_400, sentAt = 1_000))
        assertEquals("an accessibility click stops", PrimaryTap.STOP, sendButtonTap(stopAtDown = null, stopNow = true, downAt = -1, sentAt = 1_000))
        assertEquals(PrimaryTap.SEND, sendButtonTap(stopAtDown = false, stopNow = false, downAt = 1_000, sentAt = -1))
    }

    @Test
    fun `a tap that went down on Send does not stop the reply that started under it`() {
        val loading = mutableStateOf(false)
        var taps = 0
        compose.setContent {
            MaterialTheme { SendButton(loading = loading.value, empty = false, onClick = { taps++ }, onLongClick = {}) }
        }
        compose.mainClock.autoAdvance = false

        compose.onNodeWithTag("chat_send_button").performTouchInput { down(center) }
        // The reply starts while the finger is down: the button is redrawn as Stop under it.
        loading.value = true
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithContentDescription("Stop", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("chat_send_button").performTouchInput { up() }
        compose.mainClock.advanceTimeByFrame()

        assertEquals(0, taps)

        // A tap that goes down on Stop stops.
        compose.onNodeWithTag("chat_send_button").performTouchInput {
            down(center)
            up()
        }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(1, taps)
    }
}

package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F8 never looked at swipes (One UI's swipe-to-call and swipe-to-delete on a row) or at shell taps
 * (`input tap` through Shizuku or Termux), so both pressed past the hold card.
 */
class ShellAndSwipeTargetTest {

    @Test
    fun `shell taps and swipes are read as screen gestures`() {
        assertEquals(listOf(listOf(540, 2100, 540, 2100)), shellInputGestures("input tap 540 2100"))
        assertEquals(
            listOf(listOf(100, 900, 1000, 905)),
            shellInputGestures("sleep 1; input touchscreen swipe 100 900 1000 905 300"),
        )
        assertEquals(listOf(listOf(12, 34, 12, 34)), shellInputGestures("/system/bin/input tap 12.6 34"))
        assertTrue(shellInputGestures("input text 'tap 5 5'").isEmpty())
        assertTrue(shellInputGestures("pm list packages -3").isEmpty())
    }

    @Test
    fun `a shell enter key is caught`() {
        assertTrue(shellPressesEnter("input text salam && input keyevent 66"))
        assertTrue(shellPressesEnter("input keyevent KEYCODE_ENTER"))
        assertFalse(shellPressesEnter("input keyevent 4"))
    }

    @Test
    fun `a sideways swipe across a row in the phone or messages app holds`() {
        assertTrue(isRowSwipe("com.samsung.android.dialer", dx = 700, dy = 10))
        assertTrue(isRowSwipe("com.samsung.android.messaging", dx = -600, dy = 40))
        // Scrolling the list, a short nudge, or another app is not a row swipe.
        assertFalse(isRowSwipe("com.samsung.android.dialer", dx = 20, dy = -900))
        assertFalse(isRowSwipe("com.samsung.android.dialer", dx = 40, dy = 0))
        assertFalse(isRowSwipe("com.google.android.youtube", dx = 700, dy = 0))
        // A long press commits like a tap, so it is read again right before it runs too.
        assertTrue(PROBED_TOOLS.containsAll(listOf("swipe", "shizuku_exec", "tap", "long_press", "click_node")))
    }
}

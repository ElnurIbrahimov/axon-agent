package me.rerere.rikkahub.assist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import me.rerere.rikkahub.ui.overlay.overDismissTarget
import me.rerere.rikkahub.ui.overlay.snappedBubbleX

class AssistBubbleTest {

    @Test
    fun `a released bubble snaps to the nearer screen edge`() {
        // 1080 wide screen, 150 px bubble, 16 px margin.
        assertEquals(16, snappedBubbleX(left = 100, bubbleSize = 150, screenWidth = 1080, margin = 16))
        assertEquals(1080 - 150 - 16, snappedBubbleX(left = 700, bubbleSize = 150, screenWidth = 1080, margin = 16))
        // Centre exactly on the middle line goes right.
        assertEquals(1080 - 150 - 16, snappedBubbleX(left = 465, bubbleSize = 150, screenWidth = 1080, margin = 16))
        // Dragged off the left edge still comes back to the left margin.
        assertEquals(16, snappedBubbleX(left = -60, bubbleSize = 150, screenWidth = 1080, margin = 16))
    }

    @Test
    fun `the dismiss target catches a bubble whose centre is within reach`() {
        assertTrue(overDismissTarget(540, 2000, 540, 2000, hitRadius = 200))
        assertTrue(overDismissTarget(540 + 120, 2000 - 120, 540, 2000, hitRadius = 200))
        assertFalse(overDismissTarget(540 + 200, 2000 - 200, 540, 2000, hitRadius = 200))
        assertFalse(overDismissTarget(100, 400, 540, 2000, hitRadius = 200))
    }

    @Test
    fun `reopening from the bubble continues the thread for half an hour`() {
        val t = 1_000_000L
        assertEquals("c1", AssistThread.continuing(resume = true, id = "c1", touchedAtMs = t, nowMs = t + 60_000))
        assertEquals("c1", AssistThread.continuing(true, "c1", t, t + AssistThread.CONTINUE_WINDOW_MS))
        assertNull(AssistThread.continuing(true, "c1", t, t + AssistThread.CONTINUE_WINDOW_MS + 1))
        // The side button starts fresh even with a recent thread.
        assertNull(AssistThread.continuing(resume = false, id = "c1", touchedAtMs = t, nowMs = t + 1))
        assertNull(AssistThread.continuing(true, null, t, t + 1))
    }

    @Test
    fun `opening consumes the from-bubble flag`() {
        AssistThread.clear()
        AssistThread.touch("c9", nowMs = System.currentTimeMillis())
        AssistThread.resumeNext = true
        assertEquals("c9", AssistThread.takeForOpen())
        assertNull(AssistThread.takeForOpen())
        AssistThread.clear()
    }
}

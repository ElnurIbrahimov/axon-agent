package me.rerere.rikkahub.ui.pages.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Following glides, the pinned question holds, and the top fade only pays for a layer over a wallpaper. */
class ChatListScrollTest {

    @Test
    fun `following closes a share of the gap each frame, never all of it at once`() {
        // 120 Hz and 60 Hz frames both move less than a quarter of the gap.
        val at120 = followGlideStep(gapPx = 400f, dtMs = 8.3f)
        val at60 = followGlideStep(gapPx = 400f, dtMs = 16.7f)
        assertTrue(at120 > 0f && at120 < 400f * 0.25f)
        assertTrue(at60 > at120 && at60 < 400f * 0.25f)
        // About 63% of the gap is gone after one time constant, whatever the frame rate.
        var gap120 = 400f
        repeat(12) { gap120 -= followGlideStep(gap120, 70f / 12) }
        var gap60 = 400f
        repeat(6) { gap60 -= followGlideStep(gap60, 70f / 6) }
        assertEquals(400f * 0.368f, gap120, 2f)
        assertEquals(gap120, gap60, 0.5f)
    }

    @Test
    fun `a closed gap does not move the list, and a long stall cannot overshoot`() {
        assertEquals(0f, followGlideStep(gapPx = 0.4f, dtMs = 16f), 0f)
        assertEquals(0f, followGlideStep(gapPx = 300f, dtMs = 0f), 0f)
        assertTrue(followGlideStep(gapPx = 300f, dtMs = 5_000f) < 300f)
    }

    @Test
    fun `a question that slid down is put back once, only while the pin holds and the answer fits`() {
        // At the top: the room is what the screen still needs under the answer.
        val atTop = pinHold(topOffset = 0, contentEnd = 300, viewportSpan = 400, holding = true, wasAtTop = true)
        assertEquals(PinHold(roomPx = 100, reanchor = false), atTop)
        // The answer shrank at once and the list back-filled: the question is 86 px down.
        val drifted = pinHold(topOffset = 86, contentEnd = 236, viewportSpan = 400, holding = true, wasAtTop = true)
        assertEquals(250, drifted.roomPx)
        assertTrue(drifted.reanchor)
        // Not while he scrolls, the pin is gone, or the move to the top has not finished yet.
        assertFalse(pinHold(86, 236, 400, holding = false, wasAtTop = true).reanchor)
        assertFalse(pinHold(86, 236, 400, holding = true, wasAtTop = false).reanchor)
        // Not when he scrolled the question up into the slack, nor when the answer is taller than the screen.
        assertFalse(pinHold(-40, 260, 400, holding = true, wasAtTop = true).reanchor)
        assertFalse(pinHold(20, 900, 400, holding = true, wasAtTop = true).reanchor)
        assertEquals(0, pinHold(20, 900, 400, holding = true, wasAtTop = true).roomPx)
    }

    @Test
    fun `the top fade uses an offscreen layer only over a wallpaper`() {
        assertFalse(topFadeNeedsLayer(WallpaperMode.None))
        assertTrue(topFadeNeedsLayer(WallpaperMode.Gradient))
        assertTrue(topFadeNeedsLayer(WallpaperMode.Image("content://wall.png")))
    }
}

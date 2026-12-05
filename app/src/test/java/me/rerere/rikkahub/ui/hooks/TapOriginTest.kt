package me.rerere.rikkahub.ui.hooks

import androidx.compose.ui.graphics.TransformOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A page grows out of the spot just touched, shrinks back into it, and ignores old touches. */
class TapOriginTest {

    @Test
    fun `every ask for one push gets the same answer, and Back finds it as often as asked`() {
        val spot = TransformOrigin(0.2f, 0.7f)
        TapOrigin.record(spot, nowMs = 1_000L)
        // Navigation asks once for the page coming in and once for the one going out.
        assertEquals(spot, TapOrigin.takeForPush(stackSize = 3, nowMs = 1_200L))
        assertEquals(spot, TapOrigin.takeForPush(stackSize = 3, nowMs = 1_210L))
        assertEquals(spot, TapOrigin.takeForPop(stackSizeBeforePop = 3))
        assertEquals(spot, TapOrigin.takeForPop(stackSizeBeforePop = 3))
    }

    @Test
    fun `a push without a fresh touch slides, whatever came before at that depth`() {
        TapOrigin.record(TransformOrigin(0.5f, 0.5f), nowMs = 0L)
        assertNull(TapOrigin.takeForPush(stackSize = 2, nowMs = 5_000L))
        assertNull(TapOrigin.takeForPush(stackSize = 2, nowMs = 5_010L))
        assertNull(TapOrigin.takeForPop(stackSizeBeforePop = 2))
    }
}

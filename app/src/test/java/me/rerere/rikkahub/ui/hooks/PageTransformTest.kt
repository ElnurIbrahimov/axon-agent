package me.rerere.rikkahub.ui.hooks

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.material3.MotionScheme
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.TransformOrigin
import me.rerere.rikkahub.ui.theme.AppMotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The container transform's geometry, the hand-over of a card between the push that saw it and
 * the page that grows out of it, and the page transitions with animations off.
 */
class PageTransformTest {

    private val page = Size(1000f, 2000f)
    private val card = Rect(0.1f, 0.25f, 0.9f, 0.35f)

    @Test
    fun `the clip runs from the card to the whole page`() {
        assertEquals(Rect(100f, 500f, 900f, 700f), pageClipRect(card, page, 0f))
        assertEquals(Rect(0f, 0f, 1000f, 2000f), pageClipRect(card, page, 1f))
        assertEquals(Rect(50f, 250f, 950f, 1350f), pageClipRect(card, page, 0.5f))
        // Out-of-range progress (a spring's overshoot) stays inside the two ends.
        assertEquals(Rect(0f, 0f, 1000f, 2000f), pageClipRect(card, page, 1.2f))
    }

    @Test
    fun `without a card the page keeps its size and only its corners round`() {
        assertEquals(Rect(0f, 0f, 1000f, 2000f), pageClipRect(null, page, 0.3f))
        assertEquals(84f, pageClipCorner(null, 0f, pageCornerPx = 84f), 0.001f)
        assertEquals(42f, pageClipCorner(null, 0.5f, pageCornerPx = 84f), 0.001f)
        assertEquals(0f, pageClipCorner(null, 1f, pageCornerPx = 84f), 0.001f)
    }

    @Test
    fun `a card's own corner eases to square`() {
        val spot = TapSpot(TransformOrigin(0.5f, 0.3f), card, cornerPx = 55f)
        assertEquals(55f, pageClipCorner(spot, 0f, pageCornerPx = 84f), 0.001f)
        assertEquals(0f, pageClipCorner(spot, 1f, pageCornerPx = 84f), 0.001f)
    }

    @Test
    fun `a card push hands the card to the new page once, and Back hands it to the leaving page once`() {
        // Clear anything an earlier test left.
        TapOrigin.claimEnter(nowMs = 0L)
        TapOrigin.claimExit(nowMs = 0L)
        val spot = TapSpot(TransformOrigin(0.5f, 0.3f), card, cornerPx = 55f)
        TapOrigin.record(spot, nowMs = 10_000L)

        assertEquals(spot, TapOrigin.spotForPush(stackSize = 4, nowMs = 10_100L))
        assertEquals(spot, TapOrigin.spotForPush(stackSize = 4, nowMs = 10_110L))
        assertEquals(spot, TapOrigin.claimEnter(nowMs = 10_120L))
        assertNull("handed out once", TapOrigin.claimEnter(nowMs = 10_130L))

        assertEquals(spot, TapOrigin.spotForPop(stackSizeBeforePop = 4, nowMs = 20_000L))
        assertEquals(spot, TapOrigin.claimExit(nowMs = 20_010L))
        assertNull("handed out once", TapOrigin.claimExit(nowMs = 20_020L))
    }

    @Test
    fun `a card nobody claims in time is dropped`() {
        TapOrigin.claimEnter(nowMs = 0L)
        val spot = TapSpot(TransformOrigin(0.2f, 0.2f), card)
        TapOrigin.record(spot, nowMs = 30_000L)
        assertEquals(spot, TapOrigin.spotForPush(stackSize = 5, nowMs = 30_100L))
        assertNull(TapOrigin.claimEnter(nowMs = 35_000L))
    }

    @Test
    fun `a touch without bounds leaves nothing to claim`() {
        TapOrigin.claimEnter(nowMs = 0L)
        TapOrigin.record(TransformOrigin(0.5f, 0.5f), nowMs = 40_000L)
        assertEquals(TransformOrigin(0.5f, 0.5f), TapOrigin.takeForPush(stackSize = 6, nowMs = 40_100L))
        assertNull(TapOrigin.claimEnter(nowMs = 40_110L))
    }

    @Test
    fun `with animations off every page change is instant`() {
        val transitions = PageTransitions(AppMotion(MotionScheme.expressive(), reduced = true))
        listOf(transitions.push(), transitions.pop(), transitions.crossfade(), transitions.predictiveBack(0)).forEach { t ->
            assertEquals(EnterTransition.None, t.targetContentEnter)
            assertEquals(ExitTransition.None, t.initialContentExit)
        }
    }

    @Test
    fun `with animations on pages move`() {
        val transitions = PageTransitions(AppMotion(MotionScheme.expressive(), reduced = false))
        listOf(transitions.push(), transitions.pop(), transitions.predictiveBack(1)).forEach { t ->
            assertNotEquals(EnterTransition.None, t.targetContentEnter)
            assertNotEquals(ExitTransition.None, t.initialContentExit)
        }
    }
}

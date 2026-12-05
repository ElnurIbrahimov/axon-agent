package me.rerere.rikkahub.ui.components.richtext

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

/**
 * A3 - the thinking preview (and a live code block) follows growing text by gliding: lines move up
 * a fraction of a line per frame, never down, and the newest line settles fully in view. It used to
 * be a scroll box that jumped a whole line every 120 ms sample.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GlideViewportTest {

    @get:Rule
    val compose = createComposeRule()

    private var lines by mutableIntStateOf(1)
    private var maxHeight by mutableStateOf(100.dp)

    private fun show(animateHeight: Boolean = false) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            Box(Modifier.width(200.dp)) {
                GlideViewport(
                    maxHeight = maxHeight,
                    modifier = Modifier.testTag("window"),
                    animateHeight = animateHeight,
                    mode = maxHeight,
                ) {
                    repeat(lines) { i ->
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(LINE)
                                .testTag("line$i")
                        )
                    }
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
    }

    /**
     * A change made from the test, seen by the next frame. With the clock paused the write is only
     * applied when the test syncs, so without this every check would look one frame behind.
     */
    private fun change(block: () -> Unit) {
        block()
        compose.waitForIdle()
    }

    private fun top(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().positionInRoot.y

    private fun window() = compose.onNodeWithTag("window", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    @Test
    fun `lines glide up a fraction of a line per frame and never move down`() {
        show()
        val linePx = compose.onNodeWithTag("line0", useUnmergedTree = true).fetchSemanticsNode().size.height.toFloat()
        val capPx = window().top + linePx * 5 // 100dp of 20dp lines

        var before = (0 until lines).associateWith { top("line$it") }
        repeat(30) {
            change { lines += 1 }
            // A new line every 48 ms (3 frames at 60 Hz, the slower and coarser refresh rate).
            repeat(3) {
                compose.mainClock.advanceTimeByFrame()
                val now = (0 until lines).associateWith { top("line$it") }
                before.forEach { (line, wasAt) ->
                    val isAt = now.getValue(line)
                    assertTrue("line $line moved down: $wasAt -> $isAt", isAt <= wasAt + 0.5f)
                    assertTrue("line $line jumped ${wasAt - isAt}px in one frame", wasAt - isAt <= linePx / 2 + 1f)
                }
                assertTrue("the window stays within its cap", window().bottom <= capPx + 1f)
                before = now
            }
        }

        // The stream pauses: the newest line settles fully in view at the bottom.
        compose.mainClock.advanceTimeBy(200)
        val newest = top("line${lines - 1}")
        assertEquals(window().bottom, newest + linePx, 1f)
        assertTrue(newest >= window().top)
    }

    @Test
    fun `a window opened on long content shows its newest end at once`() {
        lines = 12
        show()
        val linePx = compose.onNodeWithTag("line0", useUnmergedTree = true).fetchSemanticsNode().size.height.toFloat()
        assertEquals(window().bottom, top("line11") + linePx, 1f)
        assertEquals(linePx * 5, window().height, 1f)
    }

    @Test
    fun `a short window grows with its content and does not move it`() {
        show()
        val first = top("line0")
        change { lines = 3 }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(first, top("line0"), 0.5f)
        val linePx = compose.onNodeWithTag("line0", useUnmergedTree = true).fetchSemanticsNode().size.height.toFloat()
        assertEquals(linePx * 3, window().height, 1f)
    }

    @Test
    fun `opening it to full height shows everything from the top, without a glide`() {
        lines = 12
        show()
        change { maxHeight = Dp.Infinity }
        compose.mainClock.advanceTimeByFrame()
        val linePx = compose.onNodeWithTag("line0", useUnmergedTree = true).fetchSemanticsNode().size.height.toFloat()
        assertEquals(window().top, top("line0"), 1f)
        assertEquals(linePx * 12, window().height, 1f)
    }

    @Test
    fun `with a gliding height the window grows smoothly instead of a line at once`() {
        show(animateHeight = true)
        compose.mainClock.advanceTimeBy(100)
        val linePx = compose.onNodeWithTag("line0", useUnmergedTree = true).fetchSemanticsNode().size.height.toFloat()
        assertEquals(linePx, window().height, 1f)

        change { lines = 2 }
        var previous = window().height
        var steps = 0
        repeat(20) {
            compose.mainClock.advanceTimeByFrame()
            val height = window().height
            assertTrue("never shrinks", height >= previous - 0.5f)
            assertTrue("no jump of a whole line", height - previous <= linePx / 2 + 1f)
            if (abs(height - previous) > 0.5f) steps++
            previous = height
        }
        assertEquals(linePx * 2, window().height, 1f)
        assertTrue("it took several frames", steps >= 3)
    }

    @Test
    fun `the drawn child never leaves a gap at either end of the window`() {
        // Settled: the child's bottom sits on the window's bottom.
        assertEquals(-40, glideOffset(hiddenAbovePx = 0f, top = 40f, height = 100, childHeight = 140))
        // Behind by more than what is drawn above: closes the gap at once rather than show nothing.
        assertEquals(0, glideOffset(hiddenAbovePx = 80f, top = 20f, height = 100, childHeight = 140))
        // Past the newest end (the content shrank): clamped to the end.
        assertEquals(-40, glideOffset(hiddenAbovePx = 0f, top = 90f, height = 100, childHeight = 140))
        // A child shorter than the window sits at the top.
        assertEquals(0, glideOffset(hiddenAbovePx = 0f, top = 10f, height = 100, childHeight = 60))
    }

    private companion object {
        val LINE = 20.dp
    }
}

package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.components.ui.ChainOfThought
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The live thinking preview follows the thinking by layout, not by scrolling: it is a window on the
 * newest lines (no scroll to sample, restart or lose), and a tap opens all of it. This replaced a
 * source pin on the old sampled scroll follow (A3, 2026-11-23); the glide itself is GlideViewportTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReasoningScrollThrottleTest {

    @get:Rule
    val compose = createComposeRule()

    // Built once: a new createdAt per composition would start a new thinking card each time.
    private val thinking = UIMessagePart.Reasoning(
        reasoning = (1..30).joinToString("\n\n") { "Thought number $it." },
        finishedAt = null,
    )

    private fun show() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings.dummy()) {
                MaterialTheme {
                    ChainOfThought(steps = listOf(thinking)) { step ->
                        ChatMessageReasoningStep(reasoning = step, model = null, assistant = null)
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(500)
    }

    // Where a node is laid out, not clipped by the card's size animation (or by the window itself).
    private fun SemanticsNode.laidOut(): Rect =
        Rect(positionInRoot.x, positionInRoot.y, positionInRoot.x + size.width, positionInRoot.y + size.height)

    private fun bounds(text: String): Rect =
        compose.onNodeWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNode().laidOut()

    private fun preview(): Rect =
        compose.onNodeWithTag("reasoning_preview", useUnmergedTree = true).fetchSemanticsNode().laidOut()

    @Test
    fun `the live preview is a window on the newest lines`() {
        show()
        val maxPx = with(compose.density) { 120.dp.toPx() }
        val window = preview()

        assertTrue("preview is ${window.height}px, cap $maxPx", window.height <= maxPx + 1f)
        val newest = bounds("Thought number 30.")
        assertTrue("newest line in view: $newest in $window", newest.top >= window.top - 1f && newest.bottom <= window.bottom + 1f)
        val oldest = bounds("Thought number 1.")
        assertTrue("oldest line above the window: $oldest", oldest.bottom <= window.top + 1f)
    }

    @Test
    fun `a tap on the preview opens the whole thinking in place`() {
        show()
        compose.onNodeWithTag("reasoning_preview", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.OnClick)
        repeat(5) { compose.mainClock.advanceTimeByFrame() }

        val maxPx = with(compose.density) { 120.dp.toPx() }
        val window = preview()
        assertTrue("opened to ${window.height}px", window.height > maxPx * 2)
        val oldest = bounds("Thought number 1.")
        assertTrue("the start is shown from the top: $oldest in $window", oldest.top >= window.top - 1f)
    }
}

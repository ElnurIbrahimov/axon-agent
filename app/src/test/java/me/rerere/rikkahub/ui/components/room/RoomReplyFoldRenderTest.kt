package me.rerere.rikkahub.ui.components.room

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** B1: a folding reply is cut at the fold while it arrives, and stays cut after: it never snaps shut. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomReplyFoldRenderTest {

    @get:Rule
    val compose = createComposeRule()

    private var replyHeight by mutableStateOf(0.dp)
    private var live by mutableStateOf(true)
    private var enabled by mutableStateOf(true)

    private fun show(height: Dp) {
        replyHeight = height
        compose.setContent {
            RoomReplyFold(enabled = enabled, key = "reply", maxHeight = 100.dp, modifier = Modifier.testTag(FOLD), live = live) {
                Box(Modifier.fillMaxWidth().height(replyHeight))
            }
        }
    }

    /** "Show all" is placed under the cut (it is always composed, placed only when folded). */
    private fun showAll(shown: Boolean) {
        compose.waitForIdle()
        assertEquals(shown, compose.onNodeWithText("Show all").isDisplayed())
    }

    private fun foldHeight(): Dp {
        compose.waitForIdle()
        return compose.onNodeWithTag(FOLD).getUnclippedBoundsInRoot().let { it.bottom - it.top }
    }

    @Test
    fun `while it arrives it stops at the fold, and stays folded when it settles just over`() {
        show(80.dp)
        showAll(false)
        replyHeight = 110.dp
        showAll(true)
        live = false
        showAll(true)
    }

    @Test
    fun `words still coming after the stream ends never open and then snap it shut`() {
        show(60.dp)
        val seen = mutableListOf(foldHeight())
        replyHeight = 105.dp
        seen += foldHeight()
        showAll(true)
        // The stream ended; the pacer (or a take-turns room's next step) keeps writing.
        live = false
        listOf(110.dp, 120.dp, 130.dp, 400.dp).forEach { height ->
            replyHeight = height
            val now = foldHeight()
            assertTrue("at $height: $now after ${seen.last()}", now >= seen.last())
            seen += now
        }
        showAll(true)
    }

    @Test
    fun `an older reply that comes on screen settled folds only well past the fold`() {
        live = false
        show(110.dp)
        showAll(false)
        replyHeight = 300.dp
        showAll(true)
    }

    @Test
    fun `a role that does not fold never shows Show all`() {
        enabled = false
        show(300.dp)
        showAll(false)
        live = false
        showAll(false)
    }

    private companion object {
        const val FOLD = "fold"
    }
}

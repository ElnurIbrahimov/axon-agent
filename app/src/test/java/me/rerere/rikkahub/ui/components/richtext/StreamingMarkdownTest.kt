package me.rerere.rikkahub.ui.components.richtext

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A reply being written, drawn: one caret after its last word and none in table cells (A1, G5);
 * a paragraph that has finished is not built again when the next one starts (B1, G10).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StreamingMarkdownTest {

    @get:Rule
    val compose = createComposeRule()

    private val fx = StreamFx(mutableLongStateOf(0L), mutableFloatStateOf(1f))
    private val settings = Settings.dummy()
    private val noCitation: (String) -> Unit = {}

    private fun streaming(markdown: () -> String) {
        compose.setContent {
            CompositionLocalProvider(
                LocalSettings provides settings,
                LocalStreamFx provides fx,
                LocalReplyStreaming provides true,
            ) {
                MarkdownBlock(content = markdown(), onClickCitation = noCitation)
            }
        }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
    }

    private fun carets() = compose.onAllNodes(SemanticsMatcher.keyIsDefined(StreamCaret), useUnmergedTree = true)

    @Test
    fun `a streaming reply draws one caret, after its last paragraph`() {
        streaming { "First paragraph, done.\n\nSecond paragraph being written" }
        carets().assertCountEquals(1)
    }

    @Test
    fun `a streaming table draws no caret in its cells`() {
        streaming { "| a | b | c |\n|---|---|---|\n| 1 | 2 | 3 |\n| 4 | 5 | 6 |\n| 7 | 8 | 9 |" }
        carets().assertCountEquals(0)
    }

    @Test
    fun `a finished reply draws no caret`() {
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings.dummy()) {
                MarkdownBlock(content = "First paragraph.\n\nLast paragraph.")
            }
        }
        compose.waitForIdle()
        carets().assertCountEquals(0)
    }

    @Test
    fun `a paragraph that has finished is not built again when the next one starts`() {
        val first = "The first paragraph is done."
        val second = "The second paragraph is complete now."
        var content by mutableStateOf("$first\n\n$second")
        streaming { content }
        val before = paragraphBuildCount

        compose.runOnIdle { content = "$first\n\n$second\n\nThird" }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("Third", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()

        // Only the new paragraph is built; the second keeps its text as it moves from being
        // written to finished.
        assertEquals(1, paragraphBuildCount - before)
    }
}

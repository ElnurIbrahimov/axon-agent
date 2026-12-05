package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.components.ui.ChainOfThought
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Thinking reads as one flat line in the steps line's grammar ("● Thought for 12 s ›"), not a card
 * with a lightbulb, and a tap opens the thought in place under it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ThinkingLineTest {

    @get:Rule
    val compose = createComposeRule()

    private val now = Clock.System.now()

    // Built once: a new createdAt per composition would start a new thought each time.
    private val thought = UIMessagePart.Reasoning(
        reasoning = "Weighing the cache options against the network.",
        createdAt = now - 12.seconds,
        finishedAt = now,
    )

    private fun show() {
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings.dummy()) {
                MaterialTheme {
                    // The chat's thinking-only block: it hugs its width while closed, so it is plain.
                    ChainOfThought(steps = listOf(thought), collapsedAdaptiveWidth = true) { step ->
                        ChatMessageReasoningStep(reasoning = step, model = null, assistant = null, collapsedAdaptiveWidth = true)
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `a finished thought is one line in whole seconds`() {
        show()
        compose.onNodeWithText("Thought for 12 s").assertExists()
        compose.onNodeWithText("Weighing the cache options", substring = true).assertDoesNotExist()
    }

    @Test
    fun `a tap on the line opens the thought under it`() {
        show()
        compose.onNodeWithText("Thought for 12 s").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Weighing the cache options", substring = true, useUnmergedTree = true).assertExists()
    }

    @Test
    fun `a thought's length rounds to whole seconds and never reads as zero`() {
        assertEquals(0 to 1, thinkingDurationParts(300.milliseconds))
        assertEquals(0 to 12, thinkingDurationParts(12.4.seconds))
        assertEquals(0 to 13, thinkingDurationParts(12.6.seconds))
        assertEquals(1 to 4, thinkingDurationParts(64.seconds))
        assertEquals(2 to 0, thinkingDurationParts(120.seconds))
    }
}

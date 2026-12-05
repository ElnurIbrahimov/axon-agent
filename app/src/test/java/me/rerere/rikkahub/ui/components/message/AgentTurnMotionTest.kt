package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import me.rerere.ai.ui.UIMessagePart
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** C5 - agent turns change shape in one animated beat, never by swapping or vanishing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgentTurnMotionTest {

    @get:Rule
    val compose = createComposeRule()

    private val thought = ThinkingStep.ReasoningStep(UIMessagePart.Reasoning(reasoning = "Looking at the options."))
    private val search = ThinkingStep.ToolStep(UIMessagePart.Tool(toolCallId = "c1", toolName = "search_web", input = "{}"))

    @Test
    fun `text that folds at the end of a turn shrinks away instead of vanishing`() {
        var shown by mutableStateOf(true)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            FoldAway(shown = shown) { Text("Let me check.") }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Let me check.").assertExists()

        shown = false
        // With the clock paused a write from the test is applied when the test syncs.
        compose.waitForIdle()
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Let me check.").assertExists()

        compose.mainClock.advanceTimeBy(600)
        compose.onNodeWithText("Let me check.").assertDoesNotExist()
    }

    @Test
    fun `the thinking card morphs into the steps line and never draws the new tool`() {
        var steps by mutableStateOf(listOf<ThinkingStep>(thought))
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ThinkingBlockMorph(steps = steps) { drawn, card ->
                Text(if (card) "card:${drawn.size}" else "line:${drawn.size}")
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("card:1").assertExists()

        steps = listOf(thought, search)
        compose.waitForIdle()
        repeat(30) {
            compose.mainClock.advanceTimeByFrame()
            // The card fading out keeps the steps it had; it never shows a tool row.
            compose.onAllNodesWithText("card:2").assertCountEquals(0)
        }
        compose.onNodeWithText("line:2").assertExists()
        compose.onAllNodesWithText("card:1").assertCountEquals(0)
    }
}

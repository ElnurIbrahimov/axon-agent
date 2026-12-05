package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.components.ui.ChainOfThought
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.Navigator
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A turn's steps fold behind one summary line; a tap opens them in a sheet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StepsSummaryBlockTest {

    @get:Rule
    val compose = createComposeRule()

    private val steps = listOf(
        ThinkingStep.NarrationStep(UIMessagePart.Text("Your brief is on its way")),
        ThinkingStep.ToolStep(UIMessagePart.Tool(toolCallId = "c1", toolName = "list_jobs", input = "{}")),
        ThinkingStep.ToolStep(
            UIMessagePart.Tool(
                toolCallId = "c2",
                toolName = "run_js",
                input = "{}",
                approvalState = ToolApprovalState.Denied("needs a live approval channel"),
            )
        ),
    )

    private val sheetSteps = listOf(
        ThinkingStep.ReasoningStep(UIMessagePart.Reasoning(reasoning = "Weighing whether rivals could catch up.")),
        ThinkingStep.ToolStep(
            UIMessagePart.Tool(
                toolCallId = "s1",
                toolName = "search_web",
                input = """{"query":"rival models"}""",
                output = listOf(UIMessagePart.Text("""{"items":[]}""")),
            )
        ),
    ) + steps

    private fun render(forceExpanded: Boolean = false, working: Boolean = false) {
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings.dummy()) {
                ChainOfThought(
                    steps = steps,
                    forceExpanded = forceExpanded,
                    header = { ChatMessageStepsSummary(steps = steps, working = working) },
                ) { step ->
                    when (step) {
                        is ThinkingStep.NarrationStep -> ChatMessageNarrationStep(step.text.text)
                        is ThinkingStep.ToolStep -> ChainOfThoughtStep(label = { Text("row ${step.tool.toolName}") })
                        else -> Unit
                    }
                }
            }
        }
    }

    private fun renderBlock(blockSteps: List<ThinkingStep>) {
        compose.setContent {
            CompositionLocalProvider(
                LocalSettings provides Settings.dummy(),
                LocalNavController provides Navigator(mutableListOf()),
            ) {
                MaterialTheme {
                    ChatMessageStepsBlock(steps = blockSteps, working = false) { step ->
                        when (step) {
                            is ThinkingStep.ToolStep -> ChainOfThoughtStep(label = { Text("row ${step.tool.toolName}") })
                            else -> Unit
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `collapsed shows one summary line naming the tools and the blocked count`() {
        render()

        compose.onNodeWithText("Worked through 2 steps · 1 blocked · List jobs, Run JavaScript").assertExists()
        compose.onNodeWithText("Your brief is on its way").assertDoesNotExist()
        compose.onNodeWithText("row list_jobs").assertDoesNotExist()
    }

    @Test
    fun `tapping the line opens the steps sheet - thoughts as dots, tools as icon rows`() {
        renderBlock(sheetSteps)

        compose.onNodeWithText("Worked through", substring = true).performClick()

        // The sheet takes the summary as its title; the steps do not open in place.
        compose.onAllNodesWithText("Worked through 4 steps · 1 blocked · Web search, List jobs, Run JavaScript").assertCountEquals(2)
        compose.onNodeWithText("row list_jobs").assertDoesNotExist()
        compose.onNodeWithText("Weighing whether rivals could catch up.").assertExists()
        compose.onNodeWithText("Your brief is on its way").assertExists()
        compose.onAllNodesWithTag("steps_sheet_dot", useUnmergedTree = true).assertCountEquals(2)
        compose.onNodeWithText("Search web: rival models").assertExists()
        compose.onNodeWithText("Denied: needs a live approval channel").assertExists()
        compose.onAllNodesWithTag("steps_sheet_tool", useUnmergedTree = true).assertCountEquals(3)
    }

    @Test
    fun `a tool row in the sheet opens the tool's call sheet`() {
        renderBlock(sheetSteps)
        compose.onNodeWithText("Worked through", substring = true).performClick()

        compose.onNodeWithText("Search web: rival models").performClick()

        compose.onNodeWithText("Search: rival models").assertExists()
    }

    @Test
    fun `the close button shuts the steps sheet`() {
        renderBlock(sheetSteps)
        compose.onNodeWithText("Worked through", substring = true).performClick()

        compose.onNodeWithContentDescription("Close steps").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Weighing whether rivals could catch up.").assertDoesNotExist()
    }

    @Test
    fun `a step waiting for approval holds the steps open under the reply, not in the sheet`() {
        val pending = steps + ThinkingStep.ToolStep(
            UIMessagePart.Tool(toolCallId = "c3", toolName = "send_sms", input = "{}", approvalState = ToolApprovalState.Pending)
        )
        renderBlock(pending)

        compose.onNodeWithText("row send_sms").assertExists()
        compose.onNodeWithText("Worked through", substring = true).performClick()
        compose.onAllNodesWithTag("steps_sheet_tool", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun `a step that needs attention holds the list open`() {
        render(forceExpanded = true)

        compose.onNodeWithText("row list_jobs").assertExists()
    }

    @Test
    fun `while working the line names the current step`() {
        render(working = true)

        compose.onNodeWithText("Working · Run JavaScript").assertExists()
    }

    @Test
    fun `the changed line sits under the summary line even inside a box`() {
        // ThinkingBlockMorph hosts the block in AnimatedContent, a Box: two loose children there
        // drew "Changed: ..." on top of "Worked through ...".
        val changing = listOf(
            ThinkingStep.ToolStep(
                UIMessagePart.Tool(
                    toolCallId = "t1",
                    toolName = "termux_exec",
                    input = """{"command":"opencode --version"}""",
                    output = listOf(UIMessagePart.Text("""{"effect":"done"}""")),
                )
            ),
        )
        compose.setContent {
            CompositionLocalProvider(
                LocalSettings provides Settings.dummy(),
                LocalNavController provides Navigator(mutableListOf()),
            ) {
                MaterialTheme {
                    androidx.compose.foundation.layout.Box {
                        ChatMessageStepsBlock(steps = changing, working = false) { }
                    }
                }
            }
        }

        val summary = compose.onNodeWithText("Worked through", substring = true).fetchSemanticsNode().boundsInRoot
        val changed = compose.onNodeWithText("Changed:", substring = true).fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertTrue("changed $changed overlaps summary $summary", changed.top >= summary.bottom)
    }
}

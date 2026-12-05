package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.components.richtext.CitationChip
import me.rerere.rikkahub.ui.components.ui.ChainOfThought
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The user bubble, a source chip and the steps line all still do what they did, in the new look. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MessageSurfacesTest {

    @get:Rule
    val compose = createComposeRule()

    private fun clickLabel(label: String) = SemanticsMatcher("click label $label") {
        it.config.getOrNull(SemanticsActions.OnClick)?.label == label
    }

    @Test
    fun `the user bubble shows its text and takes a tap`() {
        var taps = 0
        compose.setContent {
            MaterialTheme { UserMessageBubble(opacity = 1f, onClick = { taps++ }) { Text("Plan my week") } }
        }

        compose.onNodeWithText("Plan my week").performClick()
        assertEquals(1, taps)
    }

    @Test
    fun `a citation chip names its source and opens it`() {
        var opened = false
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(width = 120.dp, height = 20.dp)) { CitationChip(domain = "example.com", onClick = { opened = true }) }
            }
        }

        compose.onNodeWithText("example.com").performClick()
        assertTrue(opened)
    }

    @Test
    fun `the steps line says it shows the steps and opens them in a sheet`() {
        val steps = listOf<ThinkingStep>(ThinkingStep.ToolStep(UIMessagePart.Tool(toolCallId = "c1", toolName = "list_jobs", input = "{}")))
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings.dummy()) {
                MaterialTheme {
                    ChatMessageStepsBlock(steps = steps, working = false) { step ->
                        if (step is ThinkingStep.ToolStep) ChainOfThoughtStep(label = { Text("row ${step.tool.toolName}") })
                    }
                }
            }
        }

        compose.onNodeWithText("Worked through", substring = true).assert(clickLabel("Show steps")).performClick()
        compose.onNodeWithText("row list_jobs").assertDoesNotExist()
        // Rows without a title of their own read as words (humanToolName).
        compose.onNodeWithText("List jobs").assertExists()
    }

    @Test
    fun `without a sheet the flat steps line opens and closes in place`() {
        val steps = listOf<ThinkingStep>(ThinkingStep.ToolStep(UIMessagePart.Tool(toolCallId = "c1", toolName = "list_jobs", input = "{}")))
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings.dummy()) {
                MaterialTheme {
                    ChainOfThought(steps = steps, header = { ChatMessageStepsSummary(steps = steps, working = false) }) { step ->
                        if (step is ThinkingStep.ToolStep) ChainOfThoughtStep(label = { Text("row ${step.tool.toolName}") })
                    }
                }
            }
        }

        compose.onNodeWithText("Worked through", substring = true).assert(clickLabel("Expand")).performClick()
        compose.onNodeWithText("row list_jobs").assertExists()
        compose.onNodeWithText("Worked through", substring = true).assert(clickLabel("Collapse"))
    }
}

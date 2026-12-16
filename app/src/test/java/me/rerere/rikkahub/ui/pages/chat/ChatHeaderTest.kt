package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TopAppBar
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.NamedGreeting
import me.rerere.rikkahub.ui.components.ui.namedGreetingRes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The chat header names the chat and "assistant · model"; its chips yield as it narrows. */
@OptIn(ExperimentalMaterial3Api::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatHeaderTest {

    @get:Rule
    val compose = createComposeRule()

    private fun render(
        widthDp: Int,
        events: MutableList<String>,
        isEphemeral: Boolean = false,
        isFork: Boolean = false,
    ) {
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(widthDp.dp)) {
                    ChatHeaderTitle(
                        title = "Weekly plan",
                        subtitle = "Rikka · gpt-5",
                        isEphemeral = isEphemeral,
                        isFork = isFork,
                        codexFull = "5h 62% · wk 91%",
                        codexShort = "5h 62%",
                        meter = "41%",
                        meterLevel = ContextUsageLevel.OK,
                        onOpenOptions = { events += "options" },
                        onCodexClick = { events += "codex" },
                        onMeterClick = { events += "meter" },
                        onSubtitleClick = { events += "model" },
                    )
                }
            }
        }
    }

    // Robolectric's default screen is 320dp wide; a 480dp box would be clamped to it.
    @Config(qualifiers = "w480dp-h800dp")
    @Test
    fun `a wide header shows the title, assistant and model, both quotas and the meter`() {
        val events = mutableListOf<String>()
        render(widthDp = 480, events = events)

        compose.onNodeWithText("Rikka · gpt-5", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("5h 62% · wk 91%").performClick()
        compose.onNodeWithText("41%").performClick()
        // Tap the title text itself: the merged title node also spans the chip row.
        compose.onNodeWithText("Weekly plan", useUnmergedTree = true).performClick()

        assertEquals(listOf("codex", "meter", "options"), events)
    }

    @Test
    fun `tapping assistant and model opens the model picker, not the chat options`() {
        val events = mutableListOf<String>()
        render(widthDp = 340, events = events)

        compose.onNodeWithText("Rikka · gpt-5", useUnmergedTree = true).performClick()

        assertEquals(listOf("model"), events)
    }

    private fun renderModelLine(onModelClick: (() -> Unit)?) {
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(340.dp)) {
                    ChatHeaderTitle(
                        title = "Sub-agent log",
                        subtitle = "Rikka",
                        isEphemeral = false,
                        isFork = false,
                        codexFull = null,
                        codexShort = null,
                        meter = null,
                        meterLevel = null,
                        onOpenOptions = {},
                        onCodexClick = {},
                        onMeterClick = {},
                        onSubtitleClick = onModelClick,
                        modelName = "gpt-5",
                        onAssistantClick = {},
                    )
                }
            }
        }
    }

    @Test
    fun `the model's chevron shows only when the model can be changed`() {
        // A sub-agent's log is read-only: its header showed the picker's chevron and the tap did nothing useful.
        renderModelLine(onModelClick = null)
        compose.onNodeWithText("gpt-5", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag(HEADER_MODEL_CHEVRON_TAG, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun `the model's chevron shows when tapping the model opens the picker`() {
        renderModelLine(onModelClick = {})
        compose.onNodeWithTag(HEADER_MODEL_CHEVRON_TAG, useUnmergedTree = true).assertExists()
    }

    @Test
    fun `assistant and model has a 44dp touch target`() {
        render(widthDp = 340, events = mutableListOf())

        compose.onNodeWithText("Rikka · gpt-5").assertHeightIsAtLeast(44.dp)
    }

    @Test
    fun `the line's targets are 44dp, and neither the line nor the 64dp bar grows`() {
        compose.setContent {
            MaterialTheme {
                Column(Modifier.width(384.dp)) {
                    // The bar as it was: a one-line title.
                    TopAppBar(
                        modifier = Modifier.testTag("plain bar"),
                        windowInsets = WindowInsets(0, 0, 0, 0),
                        title = { Text("Weekly plan") },
                    )
                    TopAppBar(
                        modifier = Modifier.testTag("bar"),
                        windowInsets = WindowInsets(0, 0, 0, 0),
                        title = {
                            ChatHeaderTitle(
                                title = "Weekly plan",
                                subtitle = "Rikka",
                                modelName = "gpt-5",
                                isEphemeral = false,
                                isFork = false,
                                codexFull = null,
                                codexShort = null,
                                meter = "Context 60%",
                                meterLevel = ContextUsageLevel.OK,
                                meterPercent = 60,
                                onOpenOptions = {},
                                onCodexClick = {},
                                onMeterClick = {},
                                onSubtitleClick = {},
                                onAssistantClick = {},
                            )
                        },
                    )
                }
            }
        }
        val plain = compose.onNodeWithTag("plain bar").fetchSemanticsNode().boundsInRoot
        val bar = compose.onNodeWithTag("bar").fetchSemanticsNode().boundsInRoot
        // The second "Weekly plan" is the header's title column (the first is the plain bar's).
        val header = compose.onAllNodesWithText("Weekly plan")[1].fetchSemanticsNode().boundsInRoot
        val titleLine = compose.onAllNodesWithText("Weekly plan", useUnmergedTree = true)[1].fetchSemanticsNode().boundsInRoot
        val px = { dp: Int -> with(compose.density) { dp.dp.toPx() } }
        // The bar is the compact one: 64dp, taller only as far as the header's own column needs
        // (Material's rule; this test's font sets the title line taller than the phone's).
        assertEquals(px(64), plain.height, 0.5f)
        assertEquals(maxOf(px(64), header.height), bar.height, 0.5f)
        // The line stays 32dp: title line + the line + the column's 2dp padding above and below.
        assertEquals(titleLine.height + px(32) + px(4), header.height, 0.5f)
        val line = Rect(header.left, titleLine.bottom, header.right, titleLine.bottom + px(32))
        for (target in listOf(
            compose.onNodeWithText("Rikka"),
            compose.onNodeWithText("gpt-5"),
            compose.onNodeWithContentDescription("Context 60%"),
        )) {
            // 44dp to the finger (they were 32dp): 8dp up into the title line, 4dp down, which a
            // 64dp bar leaves under the line when the title line is 24dp, as on the phone.
            target.assertHeightIsAtLeast(44.dp)
            val bounds = target.fetchSemanticsNode().boundsInRoot
            assertEquals(line.top - px(8), bounds.top, 0.5f)
            assertTrue("$bounds reaches past the bar $bar", bounds.bottom <= bar.bottom + 0.5f)
        }
    }

    @Test
    fun `the title keeps its line down to the 8dp the line's targets reach into it`() {
        // The ruling (B2 #9): a target on the line reaches 8dp up into the title line (its lower
        // third on the phone) and no further. The old version of this test tapped the title's
        // middle, which held whatever the reach was; this one taps either side of the boundary.
        val events = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(384.dp)) {
                    ChatHeaderTitle(
                        title = "Weekly plan",
                        subtitle = "Rikka",
                        modelName = "gpt-5",
                        isEphemeral = false,
                        isFork = false,
                        codexFull = null,
                        codexShort = null,
                        meter = "Context 60%",
                        meterLevel = ContextUsageLevel.OK,
                        meterPercent = 60,
                        onOpenOptions = { events += "options" },
                        onCodexClick = {},
                        onMeterClick = { events += "meter" },
                        onSubtitleClick = { events += "model" },
                        onAssistantClick = { events += "assistant" },
                    )
                }
            }
        }
        val title = compose.onNodeWithText("Weekly plan", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val assistant = compose.onNodeWithText("Rikka").fetchSemanticsNode().boundsInRoot
        val px = { dp: Int -> with(compose.density) { dp.dp.toPx() } }
        // Over the title's words and the assistant's target alike.
        val x = (maxOf(title.left, assistant.left) + minOf(title.right, assistant.right)) / 2f
        val reachTop = title.bottom - px(8)
        fun tapAt(y: Float) = compose.onRoot().performTouchInput { click(Offset(x, y)) }
        // Compose widens a target under 48dp by up to 2dp each side to the finger (44dp + 2 + 2):
        // the taps keep 3dp clear of the boundary, so a reach of 8dp passes and 12dp does not.
        tapAt(title.top + 1f)
        tapAt(reachTop - px(3))
        tapAt(reachTop + px(3))
        assertEquals(listOf("options", "options", "assistant"), events)
    }

    @Test
    fun `a narrow header drops the week quota, then the meter`() {
        render(widthDp = 340, events = mutableListOf())

        compose.onNodeWithText("5h 62%").assertExists()
        compose.onNodeWithText("5h 62% · wk 91%").assertDoesNotExist()
        compose.onNodeWithText("41%").assertDoesNotExist()
    }

    @Test
    fun `an incognito branch is marked beside the title`() {
        render(widthDp = 340, events = mutableListOf(), isEphemeral = true, isFork = true)

        compose.onNodeWithContentDescription("Incognito", useUnmergedTree = true).assertExists()
        compose.onNodeWithContentDescription("Branched from another chat", useUnmergedTree = true).assertExists()
    }

    @Test
    fun `the empty chat greets the owner by name for the time of day`() {
        compose.setContent { MaterialTheme { NamedGreeting(name = "Sam", hour = 19) } }

        compose.onNodeWithText("Good evening, Sam").assertExists()
        assertEquals(R.string.chat_greeting_morning, namedGreetingRes(8))
        assertEquals(R.string.chat_greeting_afternoon, namedGreetingRes(14))
        assertEquals(R.string.chat_greeting_night, namedGreetingRes(2))
    }
}

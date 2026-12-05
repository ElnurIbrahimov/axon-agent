package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.NamedGreeting
import me.rerere.rikkahub.ui.components.ui.namedGreetingRes
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The chat header names the chat and "assistant · model"; its chips yield as it narrows. */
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
    fun `assistant and model has a touch target at least 32dp tall`() {
        render(widthDp = 340, events = mutableListOf())

        compose.onNodeWithText("Rikka · gpt-5").assertHeightIsAtLeast(32.dp)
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

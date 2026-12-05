package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The reply's stats button: a tap opens every labelled value. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatMessageNerdLineTest {

    @get:Rule
    val compose = createComposeRule()

    // 258 tokens over 2.972 s = 86.8 tokens/s, shown as "3.0s".
    private fun reply(cachedTokens: Int) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text("Hey.")),
        createdAt = LocalDateTime(2026, 11, 5, 15, 33, 0, 0),
        finishedAt = LocalDateTime(2026, 11, 5, 15, 33, 2, 972_000_000),
        usage = TokenUsage(promptTokens = 35_120, completionTokens = 258, cachedTokens = cachedTokens),
    )

    private fun show(message: UIMessage, onTraceClick: (() -> Unit)? = null) {
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings.dummy()) {
                MaterialTheme { ChatMessageNerdLine(message = message, onTraceClick = onTraceClick) }
            }
        }
    }

    @Test
    fun `the stats are one button, read out in full, with no figures under the reply`() {
        show(reply(cachedTokens = 1_054))

        compose.onAllNodesWithText("t/s", substring = true, useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText("35.1K", substring = true, useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithContentDescription(
            "Input tokens 35.1K, Output tokens 258, Speed 86.8, Duration 3.0s",
        ).assertExists()
    }

    @Test
    fun `the cache figure is hidden when nothing was cached`() {
        show(reply(cachedTokens = 0))

        compose.onNodeWithContentDescription("Input tokens 35.1K, Output tokens 258, Speed 86.8, Duration 3.0s").performClick()
        compose.onAllNodesWithText("Cached").assertCountEquals(0)
    }

    @Test
    fun `a tap opens the labelled values and links to the trace`() {
        var traces = 0
        show(reply(cachedTokens = 1_054), onTraceClick = { traces++ })

        compose.onNodeWithContentDescription("Input tokens 35.1K, Output tokens 258, Speed 86.8, Duration 3.0s").performClick()

        listOf(
            "Input tokens" to "35,120",
            "Output tokens" to "258",
            "Cached" to "3%",
            "Speed" to "86.8 tokens/s",
            "Time" to "3.0 s",
        ).forEach { (label, value) ->
            compose.onNodeWithText(label).assertExists()
            assertTrue(value, compose.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty())
        }
        compose.onNodeWithText("Why this answer").performClick()
        assertEquals(1, traces)
        compose.onAllNodesWithText("Input tokens").assertCountEquals(0)
    }
}

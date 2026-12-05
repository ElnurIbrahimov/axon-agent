package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** With the context meter drawn as a ring, what the chat has cost so far still shows beside it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HeaderCostTest {

    @get:Rule
    val compose = createComposeRule()

    private fun render(events: MutableList<String>, meterPercent: Int, cost: String?) {
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(384.dp)) {
                    ChatHeaderTitle(
                        title = "Weekly plan",
                        subtitle = "Rikka",
                        modelName = "deepseek-v4.1-flash",
                        isEphemeral = false,
                        isFork = false,
                        codexFull = null,
                        codexShort = null,
                        meter = "Context $meterPercent%",
                        meterLevel = ContextUsageLevel.OK,
                        meterPercent = meterPercent,
                        cost = cost,
                        onOpenOptions = { events += "options" },
                        onCodexClick = {},
                        onMeterClick = { events += "meter" },
                        onSubtitleClick = { events += "model" },
                        onAssistantClick = { events += "assistant" },
                    )
                }
            }
        }
    }

    @Test
    fun `the cost shows beside a quiet ring and opens the context sheet`() {
        val events = mutableListOf<String>()
        // 10% keeps the ring hidden; the cost is still on screen.
        render(events, meterPercent = 10, cost = "~$0.04")

        compose.onNodeWithText("~$0.04", useUnmergedTree = true).performClick()

        assertEquals(listOf("meter"), events)
    }

    @Test
    fun `the cost shows beside a visible ring too`() {
        render(mutableListOf(), meterPercent = 60, cost = "$1.2")

        compose.onNodeWithText("$1.2", useUnmergedTree = true).assertExists()
    }

    @Test
    fun `no cost, no text`() {
        render(mutableListOf(), meterPercent = 60, cost = null)

        compose.onNodeWithText("$", substring = true, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun `the cost waits for a whole cent`() {
        assertFalse(headerCostVisible(null))
        assertFalse(headerCostVisible(0.004))
        assertTrue(headerCostVisible(0.01))
        assertTrue(headerCostVisible(2.5))
    }
}

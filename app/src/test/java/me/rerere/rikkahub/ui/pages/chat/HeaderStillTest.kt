package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The header keeps still when the context meter appears, shows the model with a chevron next
 * to the assistant (two targets), and draws the meter as a small ring from a quarter full.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HeaderStillTest {

    @get:Rule
    val compose = createComposeRule()

    private val percentState = androidx.compose.runtime.mutableStateOf<Int?>(null)

    private fun render(events: MutableList<String>, meterPercent: Int?) {
        percentState.value = meterPercent
        compose.setContent {
            val meterPercent = percentState.value
            MaterialTheme {
                Box(Modifier.width(384.dp).testTag("header")) {
                    ChatHeaderTitle(
                        title = "Weekly plan",
                        subtitle = "Rikka",
                        modelName = "deepseek-v4.1-flash",
                        isEphemeral = false,
                        isFork = false,
                        codexFull = null,
                        codexShort = null,
                        meter = meterPercent?.let { "Context $it%" },
                        meterLevel = ContextUsageLevel.OK,
                        meterPercent = meterPercent,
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
    fun `assistant and model are two targets`() {
        val events = mutableListOf<String>()
        render(events, meterPercent = null)
        compose.onNodeWithText("Rikka", useUnmergedTree = true).performClick()
        compose.onNodeWithText("deepseek-v4.1-flash", useUnmergedTree = true).performClick()
        assertEquals(listOf("assistant", "model"), events)
    }

    @Test
    fun `the meter is a ring that opens the context sheet`() {
        val events = mutableListOf<String>()
        render(events, meterPercent = 41)
        compose.onNodeWithContentDescription("Context 41%").performClick()
        assertEquals(listOf("meter"), events)
    }

    @Test
    fun `the header line keeps its height when the meter appears`() {
        render(mutableListOf(), meterPercent = null)
        val without = compose.onNodeWithTag("header").getUnclippedBoundsInRoot().height
        percentState.value = 60
        compose.waitForIdle()
        val with = compose.onNodeWithTag("header").getUnclippedBoundsInRoot().height
        assertEquals(without, with)
    }

    @Test
    fun `the ring waits until the context is a quarter full, or tight`() {
        assertFalse(meterRingVisible(3, ContextUsageLevel.OK))
        assertTrue(meterRingVisible(25, ContextUsageLevel.OK))
        assertTrue(meterRingVisible(10, ContextUsageLevel.WARN))
    }
}

package me.rerere.rikkahub.ui.components.ui

import android.app.Application
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Brain02
import me.rerere.rikkahub.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Grouped rows as Claude-style tiles: titles, status lines, chevron taps and switches all work. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppCardGroupTest {

    @get:Rule
    val compose = createComposeRule()

    private class Recorder : HapticFeedback {
        val types = mutableListOf<HapticFeedbackType>()
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
            types += hapticFeedbackType
        }
    }

    @Test
    fun `a row shows its status as a grey second line under the title and takes a tap`() {
        var opened = 0
        compose.setContent {
            MaterialTheme {
                AppCardGroup(title = "Models") {
                    row(
                        title = "Providers",
                        subtitle = "Add an API key",
                        icon = HugeIcons.Brain02,
                        tint = 1,
                        status = "3",
                        onClick = { opened++ },
                    )
                    row(title = "Speech", subtitle = "Read replies aloud", onClick = {})
                }
            }
        }

        compose.onNodeWithText("Models").assertExists()
        // The status wins over the subtitle and sits under the title, not at the trailing edge.
        compose.onNodeWithText("Add an API key").assertDoesNotExist()
        val title = compose.onNodeWithText("Providers", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val status = compose.onNodeWithText("3", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("status top ${status.top} under title bottom ${title.bottom}", status.top >= title.bottom)
        assertEquals(title.left, status.left, 0.5f)
        // A row with no status keeps its subtitle on that line.
        compose.onNodeWithText("Read replies aloud").assertExists()
        compose.onNodeWithText("Providers").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(1, opened)
    }

    @Test
    fun `a row can take its text from string resources`() {
        compose.setContent {
            MaterialTheme {
                AppCardGroup {
                    row(title = R.string.setting_page_providers, subtitle = R.string.setting_page_providers_desc)
                }
            }
        }

        compose.onNodeWithText("Providers", substring = true).assertExists()
    }

    @Test
    fun `a switch row toggles from the row and from the switch`() {
        compose.setContent {
            var on by remember { mutableStateOf(false) }
            MaterialTheme {
                AppCardGroup {
                    row(title = "Daily safe backup", checked = on, onCheckedChange = { on = it })
                }
            }
        }
        val switch = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))

        switch.assertIsOff()
        compose.onNodeWithText("Daily safe backup").performClick()
        switch.assertIsOn()
        switch.performClick()
        switch.assertIsOff()
    }

    @Test
    fun `a switch row ticks once per toggle, from the row or from the switch`() {
        val recorder = Recorder()
        compose.setContent {
            var on by remember { mutableStateOf(false) }
            CompositionLocalProvider(LocalHapticFeedback provides recorder) {
                MaterialTheme {
                    AppCardGroup {
                        row(title = "Daily safe backup", checked = on, onCheckedChange = { on = it })
                    }
                }
            }
        }
        val switch = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))

        compose.onNodeWithText("Daily safe backup").performClick()
        compose.runOnIdle { assertEquals(listOf(HapticFeedbackType.ToggleOn), recorder.types) }
        switch.performClick()
        compose.runOnIdle {
            assertEquals(listOf(HapticFeedbackType.ToggleOn, HapticFeedbackType.ToggleOff), recorder.types)
        }
    }

    @Test
    fun `free-form items still render inside the card`() {
        compose.setContent {
            MaterialTheme {
                AppCardGroup(title = "Old") { item(headlineContent = { Text("Legacy row") }) }
            }
        }

        compose.onNodeWithText("Old").assertExists()
        compose.onNodeWithText("Legacy row").assertExists()
    }

    @Test
    fun `rows are separate tiles with a 2dp gap of the page between them`() {
        compose.setContent {
            MaterialTheme {
                AppCardGroup {
                    row(title = "First", onClick = {})
                    item(
                        modifier = Modifier.testTag("middle"),
                        leadingContent = { AppRowIcon(icon = HugeIcons.Brain02) },
                        headlineContent = { Text("Middle") },
                    )
                    row(title = "Last", icon = HugeIcons.Brain02, onClick = {})
                }
            }
        }
        val first = compose.onNodeWithText("First").fetchSemanticsNode().boundsInRoot
        val middle = compose.onNodeWithTag("middle").fetchSemanticsNode().boundsInRoot
        val last = compose.onNodeWithText("Last").fetchSemanticsNode().boundsInRoot
        fun gap(above: Float, below: Float) = with(compose.density) { (below - above).toDp() }.value

        assertEquals(2f, gap(first.bottom, middle.top), 0.5f)
        assertEquals(2f, gap(middle.bottom, last.top), 0.5f)
    }

    @Test
    fun `the group keeps its outer corners and the corners between tiles are small`() {
        val outer = RoundedCornerShape(16.dp)
        val small = CornerSize(4.dp)
        val big = CornerSize(16.dp)
        fun corners(index: Int, count: Int) = groupTileShape(index, count, outer).let {
            listOf(it.topStart, it.topEnd, it.bottomEnd, it.bottomStart)
        }

        assertEquals(listOf(big, big, big, big), corners(0, 1))
        assertEquals(listOf(big, big, small, small), corners(0, 3))
        assertEquals(listOf(small, small, small, small), corners(1, 3))
        assertEquals(listOf(small, small, big, big), corners(2, 3))
    }

    @Test
    fun `an app card shows its content and takes clicks`() {
        var taps = 0
        compose.setContent {
            MaterialTheme { AppCard(onClick = { taps++ }) { Text("Card body") } }
        }

        compose.onNodeWithText("Card body").performClick()
        assertEquals(1, taps)
    }
}

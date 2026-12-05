package me.rerere.rikkahub.ui.components.ui

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.PlusSign
import me.rerere.hugeicons.stroke.WebDesign01
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The batch-2 kit parts: the section header, the add button, full-width cards and the two-voice empty state. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PremiumKitTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a section header is announced as a heading and keeps its action`() {
        var taps = 0
        compose.setContent {
            MaterialTheme {
                AppSectionHeader(text = "Due", trailing = { AppQuietButton(onClick = { taps++ }) { Text("See all") } })
            }
        }

        compose.onNodeWithText("Due").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.onNodeWithText("See all").performClick()
        assertEquals(1, taps)
    }

    @Test
    fun `the add button is 56dp, named, and takes a tap`() {
        var taps = 0
        compose.setContent {
            MaterialTheme {
                AppFab(onClick = { taps++ }, icon = HugeIcons.PlusSign, contentDescription = "Add a commitment")
            }
        }

        compose.onNodeWithContentDescription("Add a commitment")
            .assertWidthIsEqualTo(56.dp)
            .assertHeightIsEqualTo(56.dp)
            .performClick()
        assertEquals(1, taps)
    }

    @Test
    fun `a card spans the column, a pill and an opted-out card hug their text`() {
        compose.setContent {
            MaterialTheme {
                Column(Modifier.width(300.dp)) {
                    AppCard(modifier = Modifier.testTag("card")) { Text("Short") }
                    AppCard(modifier = Modifier.testTag("pill"), shape = CircleShape) { Text("Pill") }
                    AppCard(modifier = Modifier.testTag("hug").wrapContentWidth()) { Text("Hug") }
                }
            }
        }

        compose.onNodeWithTag("card").assertWidthIsEqualTo(300.dp)
        val full = with(compose.density) { 300.dp.roundToPx() }
        val pill = compose.onNodeWithTag("pill").fetchSemanticsNode().size.width
        assertTrue("the pill hugs its text ($pill of $full)", pill < full)
        // A hugging card sits centred in the column, so its text starts well in from the edge
        // (a full-width card's text starts at its 16dp padding).
        val hugTextLeft = compose.onNodeWithText("Hug").fetchSemanticsNode().boundsInRoot.left
        assertTrue("an opted-out card hugs its text (text at $hugTextLeft of $full)", hugTextLeft > full / 4f)
    }

    @Test
    fun `a long empty state reads as a short line and a detail, with its action`() {
        var tapped = false
        compose.setContent {
            MaterialTheme {
                EmptyState(
                    icon = HugeIcons.WebDesign01,
                    text = "No runs yet. Cron jobs, workflows, sub-agents and automations appear here.",
                    actionLabel = "Open runs",
                    onAction = { tapped = true },
                )
            }
        }

        compose.onNodeWithText("No runs yet.").assertExists()
        compose.onNodeWithText("Cron jobs, workflows, sub-agents and automations appear here.").assertExists()
        compose.onNodeWithText("Open runs").performClick()
        assertTrue(tapped)
    }
}

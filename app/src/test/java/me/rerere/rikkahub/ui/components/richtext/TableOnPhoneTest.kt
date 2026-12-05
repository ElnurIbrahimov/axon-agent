package me.rerere.rikkahub.ui.components.richtext

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A reply's table has no "Table" band; its pinned full-screen button opens every row, where a tap
 * on a column's header sorts by it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TableOnPhoneTest {

    @get:Rule
    val compose = createComposeRule()

    private val table = "| Model | Price |\n|---|---|\n| Betamodel | 2 |\n| Alphamodel | 1 |"

    private fun show(markdown: String = table) {
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings.dummy()) {
                MaterialTheme { MarkdownBlock(content = markdown) }
            }
        }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
    }

    /**
     * The drawn copies of [text]. A table measures each cell once to size its columns and again to
     * draw it; the sizing pass is never placed (and hidden from accessibility), so only placed
     * nodes are what the screen shows.
     */
    private fun placed(text: String, inDialog: Boolean): List<SemanticsNode> {
        val matcher = if (inDialog) hasText(text) and hasAnyAncestor(isDialog()) else hasText(text) and !hasAnyAncestor(isDialog())
        return compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().filter { it.layoutInfo.isPlaced }
    }

    private fun topInDialog(text: String): Float = placed(text, inDialog = true).single().positionInRoot.y

    @Test
    fun `the table in a reply has no band, only its rows and a full-screen button`() {
        show()
        compose.onNodeWithText("Table").assertDoesNotExist()
        assertEquals(1, placed("Betamodel", inDialog = false).size)
        // What accessibility reads: one copy of each cell.
        compose.onNodeWithText("Betamodel").assertExists()
        compose.onNodeWithContentDescription("Open full screen").assertExists()
    }

    @Test
    fun `a frozen first column is drawn once`() {
        // Seven columns at the 72dp floor are wider than the screen, so the labels freeze.
        show("| Name | A | B | C | D | E | F |\n|---|---|---|---|---|---|---|\n| Rowlabel | 1 | 2 | 3 | 4 | 5 | 6 |")
        assertEquals(1, placed("Rowlabel", inDialog = false).size)
        compose.onNodeWithText("Rowlabel").assertExists()
    }

    @Test
    fun `full screen, a tap on a column sorts by it`() {
        show()
        compose.onNodeWithContentDescription("Open full screen").performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onNodeWithText("Tap a column to sort", substring = true).assertExists()
        // As written: Beta above Alpha.
        assertTrue(topInDialog("Betamodel") < topInDialog("Alphamodel"))

        compose.onNode(hasText("Price") and hasAnyAncestor(isDialog())).performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        // Ascending by price: Alpha (1) above Beta (2).
        assertTrue(topInDialog("Alphamodel") < topInDialog("Betamodel"))
    }
}

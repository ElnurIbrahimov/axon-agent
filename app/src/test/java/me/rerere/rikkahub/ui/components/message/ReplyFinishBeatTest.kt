package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** One finish beat: a reply's buttons wait for its last word on screen, not for the network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReplyFinishBeatTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `the last reply shows its buttons only once its last word is on screen`() {
        assertFalse(actionRowVisible(lastMessage = true, loading = false, empty = false, branchesExist = false, revealed = false, revealComplete = false))
        assertTrue(actionRowVisible(lastMessage = true, loading = false, empty = false, branchesExist = false, revealed = false, revealComplete = true))
        assertFalse(actionRowVisible(lastMessage = true, loading = true, empty = false, branchesExist = false, revealed = false, revealComplete = true))
        // An older message: a tap or its versions show the buttons, as before.
        assertTrue(actionRowVisible(lastMessage = false, loading = false, empty = false, branchesExist = true, revealed = false, revealComplete = false))
    }

    @Test
    fun `a message is complete when its stream ended and every text part is revealed`() {
        assertFalse(replyRevealComplete(loading = true, partsRevealed = listOf(true)))
        assertFalse(replyRevealComplete(loading = false, partsRevealed = listOf(true, false)))
        assertTrue(replyRevealComplete(loading = false, partsRevealed = listOf(true, true)))
        assertTrue(replyRevealComplete(loading = false, partsRevealed = emptyList()))
    }

    @Test
    fun `the button row never exists while the revealed text is shorter than the full text`() {
        var full by mutableStateOf("")
        var streaming by mutableStateOf(true)
        var shown = ""
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme {
                Column {
                    val paced = rememberPacedText(full, streaming = streaming)
                    shown = paced.text
                    Text(paced.text)
                    ReplyActionRow(
                        visible = actionRowVisible(
                            lastMessage = true,
                            loading = streaming,
                            empty = false,
                            branchesExist = false,
                            revealed = false,
                            revealComplete = replyRevealComplete(streaming, listOf(paced.revealComplete)),
                        ),
                    ) {
                        Box(Modifier.size(24.dp).testTag("actions"))
                    }
                }
            }
        }

        fun actionsShown() = compose.onAllNodesWithTag("actions").fetchSemanticsNodes().isNotEmpty()
        fun stepFrame() {
            compose.mainClock.advanceTimeByFrame()
            if (actionsShown()) assertEquals("the buttons were there while only part of the reply was", full, shown)
        }

        // A bursty stream: words land in clumps of six.
        repeat(12) { clump ->
            compose.runOnIdle { full += (1..6).joinToString(" ", postfix = " ") { "word${clump * 6 + it}" } }
            repeat(4) { stepFrame() }
        }
        // The last clump arrives with the end of the stream, so the pacer still has a tail to show.
        compose.runOnIdle {
            full += "and the last words arrive with the end"
            streaming = false
        }
        var appeared = false
        repeat(600) {
            if (!appeared) {
                stepFrame()
                appeared = actionsShown()
            }
        }
        assertTrue("the buttons come once every word is on screen", appeared)
        assertEquals(full, shown)
    }
}

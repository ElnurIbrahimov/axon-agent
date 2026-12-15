package me.rerere.rikkahub.ui.components.richtext

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A reply longer than the sync limit is parsed off the main thread, so its first frame was empty
 * and it grew a moment later: opening a chat the end was pushed off the screen, and scrolling up
 * through history the text slid under his finger. Parsed ahead, it shows in full at once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WarmParseTest {

    @get:Rule
    val compose = createComposeRule()

    // The caches are the process's: each test run writes texts no earlier run has seen.
    private val run = System.nanoTime()

    private fun longReply(tag: String) =
        (1..200).joinToString("\n\n") { "Paragraph $it of the $tag answer, with **bold** words in it, run $run." }

    @Test
    fun `a long reply parsed ahead draws in full on its first frame`() {
        val reply = longReply("warmed")
        assertTrue(reply.length > MARKDOWN_MAX_SYNC_CHARS)
        assertFalse(markdownShowsAtOnce(reply))

        warmMarkdownParse(reply)
        assertTrue(markdownShowsAtOnce(reply))

        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings()) {
                MaterialTheme { MarkdownBlock(content = reply) }
            }
        }
        compose.onNodeWithText("Paragraph 1 of the warmed answer, with bold words in it, run $run.").assertExists()
    }

    @Test
    fun `a long reply not parsed ahead still comes in empty`() {
        // What the warming is for: without it the first frame has nothing to show.
        val reply = longReply("cold")
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings()) {
                MaterialTheme { MarkdownBlock(content = reply) }
            }
        }
        compose.onNodeWithText("Paragraph 1 of the cold answer, with bold words in it, run $run.").assertDoesNotExist()
    }

    @Test
    fun `a reply's formulas are typeset with it ahead, so its first frame has no formula source`() {
        // Typeset off the main thread as it came in, a formula drew as its source first and the
        // row changed height a frame later. Learn the chat's formula style from one reply drawn,
        // get the next one ready, then show it.
        val content = mutableStateOf("Seen \$y+$run\$ before.")
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings()) {
                MaterialTheme { key(content.value) { MarkdownBlock(content = content.value) } }
            }
        }
        compose.waitForIdle()
        // Drawn in full: its formula is typeset off the main thread, which waitForIdle does not wait
        // for. Swapping while that typeset was still landing could miss the one frame this test
        // advances (the old reply was still on screen), under load only.
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("Seen \$y+$run\$ before.").fetchSemanticsNodes().isEmpty()
        }

        val reply = "Area is \$x^2+$run\$ here."
        warmMarkdownParse(reply)

        compose.mainClock.autoAdvance = false
        content.value = reply
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeByFrame()
        // The paragraph holds the typeset formula, not its source (the source stood in for it).
        compose.onNodeWithText("Area is", substring = true).assertExists()
        compose.onNodeWithText("Area is \$x^2+$run\$ here.").assertDoesNotExist()
    }

    @Test
    fun `a short reply needs no warming`() {
        assertTrue(markdownShowsAtOnce("A short answer."))
    }
}

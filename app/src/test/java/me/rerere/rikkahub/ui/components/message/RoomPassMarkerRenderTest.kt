package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.room.RoomPass
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A room member that stayed quiet, or whose call failed, is one quiet line in the transcript: its
 * name and what happened, and none of a reply's bubble, buttons or actions (there is nothing in
 * it to copy, retry or share).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomPassMarkerRenderTest {

    @get:Rule
    val compose = createComposeRule()

    private val rex = Assistant(name = "Rex")

    private fun show(marker: UIMessage, speaker: Assistant?) {
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings.dummy()) {
                MaterialTheme {
                    ChatMessage(
                        node = MessageNode(messages = listOf(marker)),
                        assistant = speaker,
                        onFork = {},
                        onRegenerate = {},
                        onEdit = {},
                        onShare = {},
                        onDelete = {},
                        onUpdate = {},
                    )
                }
            }
        }
    }

    @Test
    fun `a member who passed is one line with its name and nothing to press`() {
        show(RoomPass.marker(rex.id), rex)

        compose.onNodeWithText("Rex passed").assertExists()
        compose.onAllNodesWithText("Rex", substring = true).assertCountEquals(1)
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)
    }

    @Test
    fun `a failed call says so instead of passing`() {
        show(RoomPass.failureMarker(rex.id), rex)

        compose.onNodeWithText("Rex couldn't answer").assertExists()
        compose.onAllNodesWithText("passed", substring = true).assertCountEquals(0)
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)
    }

    @Test
    fun `a member he never named reads as the default assistant`() {
        val nameless = Assistant(name = "")
        show(RoomPass.marker(nameless.id), nameless)

        compose.onNodeWithText("Default assistant passed").assertExists()
    }

    @Test
    fun `a member no longer in the room still gets its line`() {
        show(RoomPass.marker(rex.id), speaker = null)

        compose.onNodeWithText("An assistant passed").assertExists()
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)
    }
}

package me.rerere.rikkahub.ui.components.room

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.room.RoomPresence
import me.rerere.rikkahub.ui.theme.AgentColors
import me.rerere.rikkahub.ui.theme.Kiln
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/** The group-chat layout as drawn: one name per run, no model on screen, the room's name on top. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomGroupChatRenderTest {

    @get:Rule
    val compose = createComposeRule()

    private val rex = RoomPeer(
        id = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002"),
        name = "Rex",
        avatar = Avatar.Dummy,
        ink = AgentColors.ink(Kiln.PLUM, dark = false),
    )
    private val juno = RoomPeer(
        id = Uuid.parse("cccccccc-0000-0000-0000-000000000003"),
        name = "Juno",
        avatar = Avatar.Dummy,
        ink = AgentColors.ink(Kiln.SAGE, dark = false),
    )
    private val roster = RoomRoster(hostId = rex.id, members = listOf(rex, juno))

    private fun said(peer: RoomPeer, minute: Int, text: String) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
        speakerId = peer.id,
        createdAt = LocalDateTime(2026, 11, 25, 10, minute, 0),
    )

    /** The list's room rows, with each message's words standing in for the whole message. */
    @Composable
    private fun Transcript(messages: List<UIMessage>) {
        Column {
            messages.forEachIndexed { index, message ->
                RoomRunRow(
                    speaker = roster.peer(message.speakerId)!!,
                    head = roomRunOf(messages.getOrNull(index - 1), message) == RoomRun.HEAD,
                    working = false,
                    answering = null,
                    modelLine = "Claude Opus 4.5",
                ) { Text(message.toText()) }
            }
        }
    }

    @Test
    fun `a run names its member once and the model is not on screen`() {
        val messages = listOf(
            said(rex, 0, "Gabala"),
            said(rex, 1, "or Sheki"),
            said(juno, 2, "Sheki, for the old town"),
            said(rex, 3, "Fine by me"),
        )
        compose.setContent { MaterialTheme { Transcript(messages) } }

        compose.onAllNodesWithText("Rex").assertCountEquals(2)
        compose.onAllNodesWithText("Juno").assertCountEquals(1)
        compose.onAllNodesWithText("Claude Opus 4.5").assertCountEquals(0)
        compose.onNodeWithText("or Sheki").assertExists()
    }

    @Test
    fun `long-press a member's name to see its model`() {
        compose.setContent { MaterialTheme { Transcript(listOf(said(juno, 0, "Sheki"))) } }
        compose.mainClock.autoAdvance = false

        compose.onNodeWithText("Juno").performTouchInput { longClick() }
        compose.mainClock.advanceTimeBy(400)

        compose.onNodeWithText("Claude Opus 4.5").assertExists()
    }

    @Test
    fun `a message from someone no longer in the room still says who wrote it`() {
        compose.setContent {
            MaterialTheme { RoomFormerRunRow(name = "Former member", head = true) { Text("Old words") } }
        }

        compose.onNodeWithText("Former member").assertExists()
        compose.onNodeWithText("Old words").assertExists()
    }

    @Test
    fun `an incognito or forked room shows the same marks before its name`() {
        compose.setContent {
            MaterialTheme {
                RoomTopBarTitle(
                    chatTitle = "Plans",
                    purpose = "",
                    roster = roster,
                    presence = RoomPresence.EMPTY,
                    onOpenRoom = {},
                    onOpenOptions = {},
                    onLetSpeak = {},
                    visible = true,
                    isEphemeral = true,
                    isFork = true,
                )
            }
        }

        compose.onNodeWithContentDescription("Incognito").assertExists()
        compose.onNodeWithContentDescription("Branched from another chat").assertExists()
        compose.onNodeWithText("Plans").assertExists()
    }

    @Test
    fun `the top bar is the room - its name, who is in it, never New chat`() {
        var options = 0
        compose.setContent {
            MaterialTheme {
                RoomTopBarTitle(
                    chatTitle = "",
                    purpose = "Sparring pair",
                    roster = roster,
                    presence = RoomPresence.EMPTY,
                    onOpenRoom = {},
                    onOpenOptions = { options++ },
                    onLetSpeak = {},
                    visible = true,
                )
            }
        }

        compose.onNodeWithText("Sparring pair").assertExists()
        compose.onNodeWithText("Rex, Juno").assertExists()
        compose.onAllNodesWithText("New chat").assertCountEquals(0)
        compose.onNodeWithText("Sparring pair").performClick()
        assertEquals("the name opens the chat's options", 1, options)
    }
}

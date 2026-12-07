package me.rerere.rikkahub.ui.pages.chat.room

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.ui.components.room.RoomPeer
import me.rerere.rikkahub.ui.components.room.RoomRoster
import me.rerere.rikkahub.ui.components.room.RoomRun
import me.rerere.rikkahub.ui.components.room.SideTalk
import me.rerere.rikkahub.ui.theme.AgentColors
import me.rerere.rikkahub.ui.theme.Kiln
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/** A room's rows in the transcript as drawn: whose message it is, a lone dissent, and side talk that opens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomMessageRowRenderTest {

    @get:Rule
    val compose = createComposeRule()

    private val sam = RoomPeer(
        id = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001"),
        name = "Sam",
        avatar = Avatar.Dummy,
        ink = AgentColors.ink(Kiln.OCHRE, dark = false),
    )
    private val dana = RoomPeer(
        id = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002"),
        name = "Dana",
        avatar = Avatar.Dummy,
        ink = AgentColors.ink(Kiln.PLUM, dark = false),
    )
    private val roster = RoomRoster(hostId = sam.id, members = listOf(sam, dana))

    private fun list(dissents: Map<Uuid, Uuid> = emptyMap()) = RoomListState(
        roster = roster,
        decideTallies = emptyMap(),
        sideTalkOpened = mutableStateMapOf<Uuid, Boolean>(),
        standing = null,
        standingAt = -1,
        closing = null,
        roundLine = null,
        sumUpAskedState = mutableStateOf<String?>(null),
        dissents = dissents,
        mindChanges = emptyMap(),
        agreements = emptyMap(),
        catchUpCard = null,
        foldHeight = 400.dp,
        threadDecor = emptyList(),
    )

    private fun said(speaker: Uuid?, text: String, role: MessageRole = MessageRole.ASSISTANT) = UIMessage(
        role = role,
        parts = listOf(UIMessagePart.Text(text)),
        speakerId = speaker,
    )

    private val nobody: (UIMessage) -> Assistant? = { null }

    @Test
    fun `a member's run names it once, on its first message`() {
        val first = said(dana.id, "Gabala")
        val next = said(dana.id, "or Sheki")
        val rows = list()
        compose.setContent {
            MaterialTheme {
                Column {
                    RoomMessageRow(rows, first, RoomRun.HEAD, model = null, loading = false, typingIn = false, assistantFor = nobody) { Text("Gabala") }
                    RoomMessageRow(rows, next, RoomRun.FOLLOWS, model = null, loading = false, typingIn = false, assistantFor = nobody) { Text("or Sheki") }
                }
            }
        }

        compose.onAllNodesWithText("Dana").assertCountEquals(1)
        compose.onNodeWithText("Gabala").assertExists()
        compose.onNodeWithText("or Sheki").assertExists()
    }

    @Test
    fun `someone no longer in the room keeps the name it had`() {
        val leonie = Assistant(name = "Leonie")
        compose.setContent {
            MaterialTheme {
                RoomMessageRow(
                    list(),
                    said(leonie.id, "Old words"),
                    RoomRun.HEAD,
                    model = null,
                    loading = false,
                    typingIn = false,
                    assistantFor = { leonie },
                ) { Text("Old words") }
            }
        }

        compose.onNodeWithText("Leonie").assertExists()
        compose.onNodeWithText("Old words").assertExists()
    }

    @Test
    fun `with no name left it says Former member`() {
        compose.setContent {
            MaterialTheme {
                RoomMessageRow(list(), said(Uuid.random(), "Old words"), RoomRun.HEAD, model = null, loading = false, typingIn = false, assistantFor = nobody) {
                    Text("Old words")
                }
            }
        }

        compose.onNodeWithText("Former member").assertExists()
    }

    @Test
    fun `his own message shows only its words`() {
        compose.setContent {
            MaterialTheme {
                RoomMessageRow(
                    list(),
                    said(null, "Where should we stay?", role = MessageRole.USER),
                    RoomRun.NONE,
                    model = null,
                    loading = false,
                    typingIn = false,
                    assistantFor = { Assistant(name = "Sam") },
                ) { Text("Where should we stay?") }
            }
        }

        compose.onNodeWithText("Where should we stay?").assertExists()
        compose.onAllNodesWithText("Sam").assertCountEquals(0)
        compose.onAllNodesWithText("Former member").assertCountEquals(0)
    }

    @Test
    fun `a lone dissent says so by its name, even inside a run`() {
        val message = said(dana.id, "The old town is loud at night.")
        compose.setContent {
            MaterialTheme {
                RoomMessageRow(
                    list(dissents = mapOf(message.id to dana.id)),
                    message,
                    RoomRun.FOLLOWS,
                    model = null,
                    loading = false,
                    typingIn = false,
                    assistantFor = nobody,
                ) { Text("The old town is loud at night.") }
            }
        }

        compose.onNodeWithText("Dana").assertExists()
        compose.onNodeWithText("dissents").assertExists()
    }

    @Test
    fun `a tap opens finished side talk and folds it again`() {
        val rows = list()
        val talk = SideTalk(key = Uuid.random(), members = listOf(sam.id, dana.id), count = 5)
        compose.setContent { MaterialTheme { RoomSideTalkHeader(talk = talk, list = rows) } }

        compose.onNodeWithText("worked it out", substring = true).performClick()
        compose.waitForIdle()
        assertEquals(true, rows.sideTalkOpened[talk.key])

        compose.onNodeWithText("worked it out", substring = true).performClick()
        compose.waitForIdle()
        assertEquals(false, rows.sideTalkOpened[talk.key])
    }

    @Test
    fun `side talk that is still going stays open and a tap leaves it`() {
        val rows = list()
        val talk = SideTalk(key = Uuid.random(), members = listOf(sam.id, dana.id), count = 5, live = true)
        compose.setContent { MaterialTheme { RoomSideTalkHeader(talk = talk, list = rows) } }

        compose.onNodeWithText("are working it out", substring = true).performClick()
        compose.waitForIdle()

        assertNull(rows.sideTalkOpened[talk.key])
    }
}

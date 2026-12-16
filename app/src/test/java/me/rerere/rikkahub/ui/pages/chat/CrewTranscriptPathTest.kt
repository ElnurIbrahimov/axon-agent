package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.room.RoomPresence
import me.rerere.rikkahub.ui.components.room.RoomPeer
import me.rerere.rikkahub.ui.components.room.RoomRoster
import me.rerere.rikkahub.ui.pages.chat.room.RoomListState
import me.rerere.rikkahub.ui.pages.chat.room.rememberRoomListState
import me.rerere.rikkahub.ui.theme.AgentColors
import me.rerere.rikkahub.ui.theme.Kiln
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * B7d - ChatList picks its message rows once per list, the way it does here: the room list state
 * (null without a roster, so in every 1:1 chat) goes to transcriptItems, which draws a crew chat's
 * rows (a member's run with its name, swipe to reply) only when there is one, and plain rows
 * otherwise.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrewTranscriptPathTest {

    @get:Rule
    val compose = createComposeRule()

    private val sam = RoomPeer(
        id = Uuid.parse("aaaaaaaa-0000-4000-8000-000000000001"),
        name = "Sam",
        avatar = Avatar.Dummy,
        ink = AgentColors.ink(Kiln.OCHRE, dark = false),
    )
    private val rex = RoomPeer(
        id = Uuid.parse("bbbbbbbb-0000-4000-8000-000000000002"),
        name = "Rex",
        avatar = Avatar.Dummy,
        ink = AgentColors.ink(Kiln.PLUM, dark = false),
    )
    private val roster = RoomRoster(hostId = sam.id, members = listOf(sam, rex))

    // Rex's finished answer, the one row of the chat.
    private val answer = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Gabala")), speakerId = rex.id)
    private val node = MessageNode(messages = listOf(answer))
    private val groups = listOf(AutoCompactionMessageGroup(listOf(node)))

    private fun rows() = ChatRows(
        listed = groups,
        all = groups,
        loading = false,
        lastNodeId = node.id,
        newReplies = null,
        briefTurns = emptyList(),
        separatorDates = groups.map { null },
        today = java.time.LocalDate.of(2026, 12, 16),
        fresh = HashSet(),
        reducedMotion = true,
        selectedItems = mutableStateListOf(),
        selecting = false,
        modelById = emptyMap(),
        assistantById = emptyMap(),
        asideSeparator = ", ",
        message = { _, shown, _, _, _, _ -> Text(shown.currentMessage.toText()) },
    )

    /** The list as ChatList builds it for a chat with [chatRoster] (null: a 1:1 chat); returns the state it read. */
    private fun showList(chatRoster: RoomRoster?): () -> RoomListState? {
        var read: RoomListState? = null
        compose.setContent {
            MaterialTheme {
                val crew = rememberRoomListState(
                    conversation = Conversation(assistantId = sam.id, messageNodes = listOf(node)),
                    displayGroups = groups,
                    roomRoster = chatRoster,
                    roomPresence = RoomPresence(),
                    loading = false,
                    roomSocial = false,
                    roomClaims = emptyList(),
                    modelById = emptyMap(),
                    roomCatchUp = null,
                    state = rememberLazyListState(),
                    settings = Settings.dummy(),
                    onRoomCatchUpDone = {},
                )
                read = crew
                LazyColumn {
                    transcriptItems(
                        crew = crew,
                        rows = rows(),
                        presence = RoomPresence(),
                        onReplyTo = {},
                        assistantFor = { null },
                        conversationId = "chat",
                    )
                }
            }
        }
        compose.waitForIdle()
        return { read }
    }

    private fun replyActions(): List<String> =
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .flatMap { it.config[SemanticsActions.CustomActions] }
            .map { it.label }

    @Test
    fun `a 1-1 chat has no crew state and its rows are plain`() {
        val state = showList(chatRoster = null)

        assertNull("no roster, no crew rows", state())
        compose.onNodeWithText("Gabala").assertExists()
        compose.onAllNodesWithText("Rex").assertCountEquals(0)
        compose.onAllNodesWithText("Former member").assertCountEquals(0)
        assertEquals(emptyList<String>(), replyActions())
    }

    @Test
    fun `a crew chat's rows run under the member's name and swipe to reply`() {
        val state = showList(chatRoster = roster)

        assertNotNull(state())
        compose.onNodeWithText("Gabala").assertExists()
        compose.onAllNodesWithText("Rex").assertCountEquals(1)
        assertEquals(listOf("Reply to Rex"), replyActions())
    }
}

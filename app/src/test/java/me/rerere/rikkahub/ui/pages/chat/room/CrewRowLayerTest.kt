package me.rerere.rikkahub.ui.pages.chat.room

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.room.RoomProjection
import me.rerere.rikkahub.ui.components.message.ChatMessage
import me.rerere.rikkahub.ui.components.message.messageDisplayText
import me.rerere.rikkahub.ui.components.room.RoomPeer
import me.rerere.rikkahub.ui.components.room.RoomRoster
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.Navigator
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

/**
 * B7d - a message draws its crew rows through one layer, read once. A 1:1 chat has none (no
 * roster, no layer), so his message there names no member even when it carries a crew chat's
 * annotations; a crew chat's layer draws them on the same message.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrewRowLayerTest {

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

    // His messages, with no words to draw: one answers Rex (a swipe reply), one is a whisper to Rex.
    private fun his(reason: String) = UIMessage(
        role = MessageRole.USER,
        parts = emptyList(),
        annotations = listOf(UIMessageAnnotation.RoomTurn(reason = reason, addressedBy = rex.id.toString())),
    )

    /** Both messages under [layer], as ProvideRoomLocals provides it; returns the layer the message read. */
    private fun show(layer: CrewRowLayer?): () -> CrewRowLayer? {
        var read: CrewRowLayer? = null
        compose.setContent {
            CompositionLocalProvider(
                LocalSettings provides Settings.dummy(),
                LocalNavController provides Navigator(mutableListOf()),
                LocalCrewRowLayer provides layer,
            ) {
                read = LocalCrewRowLayer.current
                MaterialTheme {
                    Column {
                        listOf(his(RoomProjection.REPLY_REASON), his(RoomProjection.WHISPER_REASON)).forEach { message ->
                            ChatMessage(
                                node = MessageNode(messages = listOf(message)),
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
        }
        compose.waitForIdle()
        return { read }
    }

    @Test
    fun `a 1-1 chat reads no crew layer and its messages name no member`() {
        // A 1:1 chat has no roster (RoomChatState.roster is null outside a room of two or more).
        val state = show(crewRowsOf(roster = null))

        assertNull(state())
        compose.onAllNodesWithText("Rex", substring = true).assertCountEquals(0)
    }

    @Test
    fun `a crew chat's layer names the member he answered and who sees his whisper`() {
        show(crewRowsOf(roster))

        compose.onNodeWithText("Rex").assertExists()
        compose.onNodeWithText("Whisper · only Rex sees this").assertExists()
    }

    @Test
    fun `a member's own label and its mentions are resolved by the crew layer only`() {
        val text = "Rex: Gabala, ask @Sam"

        val inCrewChat = messageDisplayText(text, MessageRole.ASSISTANT, null, emptyMap(), "Rex", crewRowsOf(roster))
        val withoutLayer = messageDisplayText(text, MessageRole.ASSISTANT, null, emptyMap(), "Rex", null)

        assertEquals(
            "Gabala, ask [@Sam](axon-agent:${sam.id}/${Integer.toHexString(sam.ink.ink.toArgb())})",
            inCrewChat,
        )
        assertEquals(text, withoutLayer)
    }
}

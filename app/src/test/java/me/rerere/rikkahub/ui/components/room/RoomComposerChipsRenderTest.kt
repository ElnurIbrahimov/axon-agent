package me.rerere.rikkahub.ui.components.room

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.room.RoomComposerMode
import me.rerere.rikkahub.room.RoomConfig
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

/** The room's powers one tap away: Everyone · Decide · Whisper · Team task above the composer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomComposerChipsRenderTest {

    @get:Rule
    val compose = createComposeRule()

    private val axon = RoomPeer(
        id = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001"),
        name = "Axon",
        avatar = Avatar.Dummy,
        ink = AgentColors.ink(Kiln.OCHRE, dark = false),
    )
    private val rex = RoomPeer(
        id = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002"),
        name = "Rex",
        avatar = Avatar.Dummy,
        ink = AgentColors.ink(Kiln.PLUM, dark = false),
    )
    private val roster = RoomRoster(hostId = axon.id, members = listOf(axon, rex))
    private val chips = listOf("Everyone", "Decide", "Whisper", "Team task")

    private fun show(roster: RoomRoster?, config: RoomConfig = RoomConfig()): () -> RoomComposerMode? {
        var armed by mutableStateOf<RoomComposerMode?>(null)
        compose.setContent {
            RoomComposerHead(
                roster = roster,
                config = config,
                draft = "plan the weekend",
                armed = armed,
                onArm = { armed = it },
                onDisarm = { armed = null },
            )
        }
        return { armed }
    }

    @Test
    fun `a one-to-one chat has no chips`() {
        show(roster = null)
        chips.forEach { compose.onAllNodesWithText(it).assertCountEquals(0) }
    }

    @Test
    fun `a room shows the four chips above the To-line`() {
        show(roster)
        chips.forEach { compose.onNodeWithText(it).assertExists() }
        compose.onNodeWithText("Whoever has something to add").assertExists()
    }

    @Test
    fun `a chip arms its mode, and a bar with its name and a cross takes the To-line place`() {
        val armed = show(roster)
        compose.onNodeWithText("Decide").performClick()
        assertEquals(RoomComposerMode.Decide, armed())
        compose.onAllNodesWithText("Decide").assertCountEquals(2)
        compose.onNodeWithContentDescription("Turn off Decide").assertExists()
        compose.onAllNodesWithText("Whoever has something to add").assertCountEquals(0)

        // Another chip replaces it.
        compose.onNodeWithText("Team task").performClick()
        assertEquals(RoomComposerMode.TeamTask, armed())
        compose.onNodeWithContentDescription("Turn off Team task").assertExists()
        compose.onAllNodesWithText("Decide").assertCountEquals(1)

        // The cross disarms; the To-line comes back.
        compose.onNodeWithContentDescription("Turn off Team task").performClick()
        assertNull(armed())
        compose.onNodeWithText("Whoever has something to add").assertExists()
    }

    @Test
    fun `Whisper asks which member, then arms Whisper to that member`() {
        val armed = show(roster)
        compose.onNodeWithText("Whisper").performClick()
        assertNull("opening the choice arms nothing", armed())
        compose.onNodeWithText("Whisper to Rex").performClick()
        assertEquals(RoomComposerMode.Whisper(rex.id), armed())
        compose.onNodeWithText("Whisper to Rex").assertExists()
        compose.onNodeWithContentDescription("Turn off Whisper to Rex").assertExists()
    }

    @Test
    fun `a room saved to take turns offers the same four chips and To-line as any room`() {
        show(roster, RoomConfig(parallel = false))
        // Every room answers through the one in-turn engine, so nothing is held back here.
        chips.forEach { compose.onNodeWithText(it).assertExists() }
        compose.onNodeWithText("Whoever has something to add").assertExists()
    }

    @Test
    fun `an @everyone draft reads Everyone answers in a room saved to take turns too`() {
        compose.setContent {
            RoomComposerHead(
                roster = roster,
                config = RoomConfig(parallel = false),
                draft = "@everyone which day works?",
                armed = null,
                onArm = {},
                onDisarm = {},
            )
        }
        compose.onNodeWithText("Everyone answers").assertExists()
    }

    @Test
    fun `Run as team task arms Team task with the goal`() {
        var armed: Pair<RoomComposerMode, String>? = null
        compose.setContent {
            CompositionLocalProvider(LocalRoomComposer provides { mode, text -> armed = mode to text }) {
                TeamProposalButton(goal = "compare three hotels")
            }
        }
        compose.onNodeWithText("Run as team task").performClick()
        assertEquals(RoomComposerMode.TeamTask to "compare three hotels", armed)
    }
}

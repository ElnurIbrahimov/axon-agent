package me.rerere.rikkahub.ui.components.room

import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.subagent.MemberLive
import me.rerere.rikkahub.subagent.SubAgentProfile
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * B7c - the side panel's one Crew section (it replaces the Team and Rooms sections): the current
 * assistant's crew with what each is doing, then the crew chats and "New crew chat"; with neither,
 * one "Add a crew member" row.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DrawerCrewSectionRenderTest {

    @get:Rule
    val compose = createComposeRule()

    private val lead = Assistant(name = "Marianne")
    private val rex = Assistant(name = "Rex")
    private val scout = SubAgentProfile(name = "Scout", description = "Web research with sources")
    private val quant = SubAgentProfile(name = "Quant", enabled = false)
    private val trip = Conversation(
        assistantId = lead.id,
        title = "Trip planning",
        messageNodes = emptyList(),
        participants = listOf(lead.id, rex.id),
        roomHostId = lead.id,
        roomMode = RoomMode.MENTION,
    )

    private class Taps {
        var seat: SubAgentProfile? = null
        var add = 0
        var room: Conversation? = null
        var newRoom = 0
    }

    private fun show(
        seats: List<SubAgentProfile>,
        rooms: List<Conversation>,
        live: Map<String, MemberLive> = emptyMap(),
    ): Taps {
        val taps = Taps()
        compose.setContent {
            DrawerCrewSection(
                ownerId = lead.id,
                seats = seats,
                live = MutableStateFlow(live),
                rooms = rooms,
                currentId = Uuid.random(),
                assistants = listOf(lead, rex),
                running = emptySet(),
                onOpenSeat = { taps.seat = it },
                onAddSeat = { taps.add++ },
                onOpen = { taps.room = it },
                onNewRoom = { taps.newRoom++ },
            )
        }
        return taps
    }

    @Test
    fun `one Crew section lists the crew, then the crew chats and New crew chat`() {
        val taps = show(listOf(scout, quant), listOf(trip))

        compose.onNodeWithText("Crew").assertExists()
        compose.onNodeWithText("Scout").assertExists()
        compose.onNodeWithText("Web research with sources").assertExists()
        compose.onNodeWithText("Off").assertExists()
        compose.onNodeWithText("Trip planning").performClick()
        assertEquals(trip.id, taps.room?.id)
        compose.onNodeWithText("New crew chat").performClick()
        assertEquals(1, taps.newRoom)
        compose.onNodeWithText("Scout").performClick()
        assertEquals(scout.id, taps.seat?.id)
        compose.onNodeWithContentDescription("Add a crew member").performClick()
        assertEquals(1, taps.add)
        listOf("Rooms", "Team").forEach { compose.onAllNodesWithText(it).assertCountEquals(0) }
    }

    @Test
    fun `a crew member at work says what it is doing`() {
        val live = MemberLive(
            runId = "run-1",
            agentId = scout.id.toString(),
            agentName = "Scout",
            state = MemberState.TOOL,
            activity = "search_web",
            startedAtMs = 1,
        )
        show(listOf(scout), emptyList(), mapOf("run-1" to live))

        compose.onNodeWithText("Searching the web").assertExists()
        compose.onNodeWithText("1 working", substring = true).assertExists()
    }

    @Test
    fun `no crew and no crew chat is one Add a crew member row`() {
        val taps = show(emptyList(), emptyList())

        compose.onNodeWithText("Add a crew member: helpers this assistant can hand work to").performClick()
        assertEquals(1, taps.add)
        compose.onAllNodesWithText("New crew chat").assertCountEquals(0)
    }

    @Test
    fun `crew chats without a crew of his own still show, with no empty row`() {
        show(emptyList(), listOf(trip))

        compose.onNodeWithText("Trip planning").assertExists()
        compose.onNodeWithText("New crew chat").assertExists()
        compose.onAllNodesWithText("Add a crew member: helpers this assistant can hand work to").assertCountEquals(0)
    }

    @Test
    fun `a new agent from a template is named apart from the assistants he sees, not hidden crew members`() {
        val hidden = Assistant(name = "Penny", tags = listOf(me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID))
        assertEquals(listOf("Marianne", "Rex"), visibleAgentNames(listOf(lead, rex, hidden)))
    }
}

package me.rerere.rikkahub.ui.pages.chat.room

import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.RoomConfig
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomScheduler
import me.rerere.rikkahub.room.TeamPhase
import me.rerere.rikkahub.room.TeamTaskState
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.ui.pages.chat.moveTargets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * B7c - a 1:1 chat with a lead and the crew chat it can become: who its crew-task card shows,
 * when "Bring the crew in" is offered and what it makes; and hidden crew members never offered as
 * a place to move a chat.
 */
class CrewChatTest {

    private fun member(name: String) = Assistant(id = Uuid.random(), name = name, tags = listOf(CREW_MEMBERS_TAG_ID))

    private val scout = member("Scout")
    private val ward = member("Ward")
    private val quant = member("Quant")
    private val lead = Assistant(
        name = "Marianne",
        subAgents = listOf(
            SubAgentProfile(name = "Scout", linkedAssistantId = scout.id),
            SubAgentProfile(name = "Quant", enabled = false, linkedAssistantId = quant.id),
            SubAgentProfile(name = "Ward", linkedAssistantId = ward.id),
            SubAgentProfile(name = "Gone", linkedAssistantId = Uuid.random()),
        ),
    )
    private val plain = Assistant(name = "Plain")
    private val assistants = listOf(lead, plain, scout, ward, quant)

    private fun chat(with: Assistant = lead, mode: RoomMode = RoomMode.NONE, config: RoomConfig = RoomConfig(), participants: List<Uuid> = emptyList()) =
        Conversation(assistantId = with.id, messageNodes = emptyList(), roomMode = mode, roomConfig = config, participants = participants)

    @Test
    fun `a 1-1 chat's crew is the lead and the crew members who can work, in roster order`() {
        assertEquals(listOf(lead.id, scout.id, ward.id), CrewChat.oneToOneRoster(chat(), lead, assistants))
        assertTrue(CrewChat.canBringIn(chat(), lead, assistants))
    }

    @Test
    fun `no crew in a crew chat, for a lead without one, or for no lead`() {
        assertTrue(CrewChat.oneToOneRoster(chat(mode = RoomMode.MENTION), lead, assistants).isEmpty())
        assertTrue(CrewChat.oneToOneRoster(chat(with = plain), plain, assistants).isEmpty())
        assertTrue(CrewChat.oneToOneRoster(chat(), null, assistants).isEmpty())
        assertFalse(CrewChat.canBringIn(chat(with = plain), plain, assistants))
        assertFalse(CrewChat.canBringIn(chat(mode = RoomMode.MENTION), lead, assistants))
    }

    @Test
    fun `a 1-1 chat's composer shows its crew, or the lead alone with the crew gone while its task is still open`() {
        assertEquals(CrewChat.OneToOneCrew(listOf(lead.id, scout.id, ward.id), canWork = true, gone = false), CrewChat.oneToOne(chat(), lead, assistants))
        val open = RoomConfig(teamTask = TeamTaskState(id = "t", goal = "g", lead = plain.id.toString(), phase = TeamPhase.ASK_OWNER))
        assertEquals(CrewChat.OneToOneCrew(listOf(plain.id), canWork = false, gone = true), CrewChat.oneToOne(chat(with = plain, config = open), plain, assistants))
        val done = RoomConfig(teamTask = TeamTaskState(id = "t", goal = "g", lead = plain.id.toString(), phase = TeamPhase.DONE))
        assertEquals(CrewChat.OneToOneCrew(emptyList(), canWork = false, gone = false), CrewChat.oneToOne(chat(with = plain, config = done), plain, assistants))
        assertEquals("a crew chat is not a 1:1", emptyList<Uuid>(), CrewChat.oneToOne(chat(mode = RoomMode.MENTION, config = open), lead, assistants).cardIds)
    }

    @Test
    fun `bringing the crew in makes a crew chat led by the chat's assistant, answering on mention, its kind untouched`() {
        val before = chat(config = RoomConfig(kind = RoomKind.SOCIAL, purpose = "weekend"))
        val after = CrewChat.bringIn(before, lead, assistants)

        assertEquals(listOf(lead.id, scout.id, ward.id), after.participants)
        assertEquals(lead.id, after.roomHostId)
        assertEquals(RoomMode.MENTION, after.roomMode)
        assertEquals(before.roomConfig, after.roomConfig)
        assertEquals(before.id, after.id)
    }

    @Test
    fun `a chat he ended keeps its members, the crew joins after them, and six is the cap`() {
        val others = List(4) { Assistant(name = "Other $it") }
        val ended = chat(participants = listOf(lead.id) + others.map { it.id })
        val after = CrewChat.bringIn(ended, lead, assistants + others)

        assertEquals(RoomScheduler.MAX_MEMBERS, after.participants.size)
        assertEquals(listOf(lead.id) + others.map { it.id } + scout.id, after.participants)
    }

    @Test
    fun `members who were deleted are not counted toward the cap`() {
        val others = List(4) { Assistant(name = "Other $it") }
        val gone = List(3) { Uuid.random() }
        val ended = chat(participants = listOf(lead.id) + gone + others.map { it.id })
        val after = CrewChat.bringIn(ended, lead, assistants + others)

        assertEquals(listOf(lead.id) + others.map { it.id } + scout.id, after.participants)
    }

    @Test
    fun `a 1-1 whose crew task is over comes in talk-only, one with a task running keeps it`() {
        val finished = RoomConfig(teamTask = TeamTaskState(id = "t", goal = "g", lead = lead.id.toString(), phase = TeamPhase.DONE))
        assertEquals(RoomKind.SOCIAL, CrewChat.bringIn(chat(config = finished), lead, assistants).roomConfig.kindOf())
        val running = RoomConfig(teamTask = TeamTaskState(id = "t", goal = "g", lead = lead.id.toString(), phase = TeamPhase.RUNNING))
        assertEquals(running, CrewChat.bringIn(chat(config = running), lead, assistants).roomConfig)
        val work = RoomConfig(kind = RoomKind.WORK, teamTask = finished.teamTask)
        assertEquals("his own pick stays", RoomKind.WORK, CrewChat.bringIn(chat(config = work), lead, assistants).roomConfig.kindOf())
    }

    @Test
    fun `nothing changes in a crew chat already, or with no crew member who can work`() {
        val room = chat(mode = RoomMode.OPEN_FLOOR, participants = listOf(lead.id, plain.id))
        assertSame(room, CrewChat.bringIn(room, lead, assistants))
        val alone = chat(with = plain)
        assertSame(alone, CrewChat.bringIn(alone, plain, assistants))
    }

    @Test
    fun `a chat is never moved to a hidden crew member`() {
        val settings = Settings.dummy().copy(assistants = assistants)
        assertEquals(listOf(lead, plain), moveTargets(settings))
    }
}

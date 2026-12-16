package me.rerere.rikkahub.ui.pages.assistant

import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.seedAssistants
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** No assistant is built in for good: the shipped ones can be deleted and stay deleted. */
class AssistantRemovalTest {

    private val mine = Assistant(id = Uuid.random(), name = "Marianne")
    private val shipped = Assistant(id = DEFAULT_ASSISTANT_ID, name = "Shirogane")

    @Test
    fun `a fresh install starts with the shipped assistants`() {
        assertTrue(seedAssistants(emptyList()).any { it.id == DEFAULT_ASSISTANT_ID })
    }

    @Test
    fun `a deleted shipped assistant is not brought back on the next start`() {
        assertEquals(listOf(mine.id), seedAssistants(listOf(mine)).map { it.id })
    }

    @Test
    fun `any assistant can be deleted while another one is left`() {
        assertTrue(canDeleteAssistant(count = 2))
        assertFalse("the last assistant stays", canDeleteAssistant(count = 1))
    }

    @Test
    fun `deleting the selected assistant selects one that is left`() {
        val settings = Settings(assistants = listOf(shipped, mine), assistantId = shipped.id)
        val after = settings.removingAssistant(shipped.id)
        assertEquals(listOf(mine.id), after.assistants.map { it.id })
        assertEquals(mine.id, after.assistantId)
    }

    @Test
    fun `the last assistant is never removed`() {
        val settings = Settings(assistants = listOf(mine), assistantId = mine.id)
        assertEquals(listOf(mine.id), settings.removingAssistant(mine.id).assistants.map { it.id })
    }

    private val member = Assistant(id = Uuid.random(), name = "Scout", tags = listOf(CREW_MEMBERS_TAG_ID))

    @Test
    fun `crew members do not count as an assistant left to chat with`() {
        // B7a fix round: with his only assistant gone, a hidden member became the current one and
        // the real assistant's chats, memories and files were deleted.
        val settings = Settings(assistants = listOf(member, mine), assistantId = mine.id)

        assertFalse("his only assistant stays", canDeleteAssistant(settings, mine))
        assertTrue("a member can always go: its lead stays", canDeleteAssistant(settings, member))
        assertSame("removing his only assistant is refused", settings, settings.removingAssistant(mine.id))
        assertEquals(listOf(mine.id), settings.removingAssistant(member.id).assistants.map { it.id })
    }

    @Test
    fun `deleting the selected assistant selects one he can chat with, never a member`() {
        val settings = Settings(assistants = listOf(shipped, member, mine), assistantId = shipped.id)

        assertTrue(canDeleteAssistant(settings, shipped))
        assertEquals(mine.id, settings.removingAssistant(shipped.id).assistantId)
    }

    @Test
    fun `deleting a crew member takes the seats linking to it with it, and undo puts them back`() {
        // B7 design §3.6 (fix round): a seat left behind failed every dispatch to it.
        val other = me.rerere.rikkahub.subagent.SubAgentProfile(name = "Critic", linkedAssistantId = Uuid.random())
        val seat = me.rerere.rikkahub.subagent.SubAgentProfile(name = "Scout", linkedAssistantId = member.id)
        val lead = mine.copy(subAgents = listOf(seat, other))
        val settings = Settings(assistants = listOf(lead, member), assistantId = lead.id)

        val gone = settings.seatsLinkingTo(member.id)
        val after = settings.removingAssistant(member.id)

        assertEquals("the other seat stays", listOf(other.id), after.assistants.single().subAgents.map { it.id })
        assertEquals(listOf(RemovedSeat(lead.id, 0, seat)), gone)
        val undone = after.copy(assistants = after.assistants + member).restoringSeats(gone)
        assertEquals("back where it sat", listOf(seat.id, other.id), undone.assistants.first { it.id == lead.id }.subAgents.map { it.id })
        assertSame("nothing to put back", undone, undone.restoringSeats(gone))
    }
}

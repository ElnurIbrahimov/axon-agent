package me.rerere.rikkahub.ui.components.subagent

import me.rerere.ai.provider.CustomHeader
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.data.model.CrewIds
import me.rerere.rikkahub.data.model.isCrewMember
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.subagent.SubAgentTemplates
import me.rerere.rikkahub.subagent.TeammateLook
import me.rerere.rikkahub.ui.pages.assistant.detail.withCrewSeatsFollowing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * B7c - saving a seat from the side panel's sheet (design §2.1), and the crew member's own editor:
 * a new seat gets its crew member in the same write; an edit writes to the member only what he
 * changed in the sheet; the member's name and face reach every seat running as it, never giving
 * two seats on one crew the same name; a seat linked to one of his own assistants changes nothing
 * but itself.
 */
class CrewSeatSaveTest {

    private val leadModel = Uuid.random()
    private val lead = Assistant(name = "Marianne", chatModelId = leadModel, localTools = listOf(LocalToolOption.SubAgents))

    private fun settings(vararg assistants: Assistant) = Settings.dummy().copy(assistants = assistants.toList(), assistantTags = emptyList())

    private fun member(name: String, prompt: String = "", model: Uuid? = null) =
        Assistant(name = name, systemPrompt = prompt, chatModelId = model, tags = listOf(CREW_MEMBERS_TAG_ID))

    private fun Settings.seatsOf(id: Uuid) = assistants.first { it.id == id }.subAgents

    @Test
    fun `a new seat gets its crew member, linked, with what he typed`() {
        val seat = SubAgentProfile(name = " Scout ", description = "Finds sources", systemPrompt = "You research.", memory = SubAgentTemplates.MEMORY_OWN)

        val saved = SubAgentRosterOps.saveCrewSeat(settings(lead), lead.id, seat)!!

        val memberId = CrewIds.member(lead.id.toString(), seat.id)
        val onLead = saved.seatsOf(lead.id).single()
        assertEquals(memberId, onLead.linkedAssistantId)
        assertEquals("Scout", onLead.name)
        assertEquals(SubAgentTemplates.MEMORY_OWN, onLead.memory)
        val made = saved.assistants.single { it.id == memberId }
        assertTrue(made.isCrewMember())
        assertEquals("Scout", made.name)
        assertEquals("You research.", made.systemPrompt)
        assertEquals("no model picked: the lead's, as the sheet says", leadModel, made.chatModelId)
        assertEquals("Finds sources", made.roomRole)
        assertTrue("its own memory is the member's", made.enableMemory)
        assertTrue(saved.assistantTags.any { it.id == CREW_MEMBERS_TAG_ID })
    }

    @Test
    fun `a seat whose lead is gone is not saved`() {
        assertNull(SubAgentRosterOps.saveCrewSeat(settings(lead), Uuid.random(), SubAgentProfile(name = "Scout")))
    }

    @Test
    fun `an edit writes the crew member and mirrors its name and face onto the other seats running as it`() {
        val scout = member("Scout", "Old.").copy(roomRole = "Finds sources")
        val seat = SubAgentProfile(name = "Scout", linkedAssistantId = scout.id, modelId = Uuid.random())
        val other = Assistant(name = "Planner", subAgents = listOf(SubAgentProfile(name = "Scout", linkedAssistantId = scout.id)))
        val start = settings(lead.copy(subAgents = listOf(seat)), scout, other)
        val opened = SubAgentRosterOps.draftOf(seat, start.assistants)
        val picked = Uuid.random()
        val edited = opened.copy(name = "Atlas", systemPrompt = "New.", modelId = picked, look = TeammateLook("ring", "gold"), accent = "plum")

        val saved = SubAgentRosterOps.saveCrewSeat(start, lead.id, edited, opened)!!

        val made = saved.assistants.single { it.id == scout.id }
        assertEquals("Atlas", made.name)
        assertEquals("New.", made.systemPrompt)
        assertEquals(picked, made.chatModelId)
        assertEquals(TeammateLook("ring", "gold"), made.look)
        assertEquals("plum", made.accent)
        assertEquals("the routing line he left alone keeps the member's role", "Finds sources", made.roomRole)
        assertNull("the member's model is the one", saved.seatsOf(lead.id).single().modelId)
        val mirrored = saved.seatsOf(other.id).single()
        assertEquals("Atlas", mirrored.name)
        assertEquals("plum", mirrored.accent)
    }

    @Test
    fun `what he left alone in the sheet keeps what he set on the Crew members page`() {
        // Renamed, given a role and memory on the Crew members page since the seat was saved.
        val scout = member("Atlas Prime", "Find sources.").copy(roomRole = "Primary sources", enableMemory = true, accent = "teal")
        val seat = SubAgentProfile(name = "Scout", linkedAssistantId = scout.id, description = "Finds sources", accent = "sage")
        val start = settings(lead.copy(subAgents = listOf(seat)), scout)
        val opened = SubAgentRosterOps.draftOf(seat, start.assistants)
        assertEquals("the sheet shows the member as it is", "Atlas Prime", opened.name)
        assertEquals("teal", opened.accent)
        assertEquals(SubAgentTemplates.MEMORY_OWN, opened.memory)

        val saved = SubAgentRosterOps.saveCrewSeat(start, lead.id, opened.copy(systemPrompt = "Find primary sources."), opened)!!

        val made = saved.assistants.single { it.id == scout.id }
        assertEquals("Find primary sources.", made.systemPrompt)
        assertEquals("Atlas Prime", made.name)
        assertEquals("Primary sources", made.roomRole)
        assertTrue(made.enableMemory)
        assertEquals("teal", made.accent)
        assertEquals("Atlas Prime", saved.seatsOf(lead.id).single().name)
    }

    @Test
    fun `clearing the model leaves the member on the app's default, as the sheet says`() {
        val scout = member("Scout", model = Uuid.random())
        val seat = SubAgentProfile(name = "Scout", linkedAssistantId = scout.id)
        val start = settings(lead.copy(subAgents = listOf(seat)), scout)
        val opened = SubAgentRosterOps.draftOf(seat, start.assistants)

        val saved = SubAgentRosterOps.saveCrewSeat(start, lead.id, opened.copy(modelId = null), opened)!!

        assertNull(saved.assistants.single { it.id == scout.id }.chatModelId)
    }

    @Test
    fun `a seat linked to one of his own assistants never renames the other seats linked to it, nor the assistant`() {
        val coder = Assistant(name = "Coder", systemPrompt = "Mine.")
        val dev = SubAgentProfile(name = "Dev", linkedAssistantId = coder.id)
        val other = Assistant(name = "Planner", subAgents = listOf(SubAgentProfile(name = "Coder", linkedAssistantId = coder.id)))
        val start = settings(lead.copy(subAgents = listOf(dev)), coder, other)

        val saved = SubAgentRosterOps.saveCrewSeat(start, lead.id, dev.copy(name = "Builder", systemPrompt = "Changed."), dev)!!

        assertEquals(coder, saved.assistants.single { it.id == coder.id })
        assertEquals("Builder", saved.seatsOf(lead.id).single().name)
        assertEquals("Coder", saved.seatsOf(other.id).single().name)
    }

    @Test
    fun `a mirrored name another seat on that crew already has stays as it was there`() {
        val scout = member("Scout")
        val seat = SubAgentProfile(name = "Scout", linkedAssistantId = scout.id)
        // On this lead's crew a second seat runs as the same member (a copied lead shares them).
        val twin = SubAgentProfile(name = "Scout too", linkedAssistantId = scout.id)
        // On another crew "Atlas" is taken already.
        val other = Assistant(
            name = "Planner",
            subAgents = listOf(SubAgentProfile(name = "Atlas"), SubAgentProfile(name = "Scout", linkedAssistantId = scout.id)),
        )
        val start = settings(lead.copy(subAgents = listOf(seat, twin)), scout, other)
        val opened = SubAgentRosterOps.draftOf(seat, start.assistants)

        val saved = SubAgentRosterOps.saveCrewSeat(start, lead.id, opened.copy(name = "Atlas"), opened)!!

        assertEquals(listOf("Atlas", "Scout too"), saved.seatsOf(lead.id).map { it.name })
        assertEquals(listOf("Atlas", "Scout"), saved.seatsOf(other.id).map { it.name })
        listOf(lead.id, other.id).forEach { id ->
            val names = saved.seatsOf(id).map { it.name.lowercase() }
            assertEquals("no two seats with one name on a crew", names.size, names.toSet().size)
        }
    }

    @Test
    fun `renaming a crew member on the Crew members page reaches every seat running as it`() {
        val scout = member("Scout")
        val leadWithSeat = lead.copy(subAgents = listOf(SubAgentProfile(name = "Scout", linkedAssistantId = scout.id), SubAgentProfile(name = "Atlas")))
        val other = Assistant(name = "Planner", subAgents = listOf(SubAgentProfile(name = "Scout", linkedAssistantId = scout.id)))
        val renamed = scout.copy(name = "Atlas", accent = "plum")

        val after = withCrewSeatsFollowing(renamed, listOf(leadWithSeat, renamed, other))

        assertEquals("taken on that crew: kept", listOf("Scout", "Atlas"), after.first { it.id == lead.id }.subAgents.map { it.name })
        assertEquals("plum", after.first { it.id == lead.id }.subAgents.first().accent)
        assertEquals("Atlas", after.first { it.id == other.id }.subAgents.single().name)
        val notAMember = Assistant(name = "Plain")
        assertEquals(listOf(leadWithSeat, notAMember), withCrewSeatsFollowing(notAMember, listOf(leadWithSeat, notAMember)))
    }

    @Test
    fun `the sheet starts from the crew member as it is`() {
        val model = Uuid.random()
        val scout = member("Scout", "Find sources.", model).copy(look = TeammateLook("ring", "gold"), accent = "plum")
        val seat = SubAgentProfile(name = "stale", systemPrompt = "stale", accent = "sage", linkedAssistantId = scout.id)

        val draft = SubAgentRosterOps.draftOf(seat, listOf(lead, scout))

        assertEquals("Scout", draft.name)
        assertEquals("Find sources.", draft.systemPrompt)
        assertEquals(model, draft.modelId)
        assertEquals(TeammateLook("ring", "gold"), draft.look)
        assertEquals("plum", draft.accent)
        assertEquals(SubAgentTemplates.MEMORY_NONE, draft.memory)
        assertFalse(draft.memory == SubAgentTemplates.MEMORY_OWN)
        val shared = SubAgentRosterOps.draftOf(seat.copy(memory = SubAgentTemplates.MEMORY_SHARED), listOf(lead, scout.copy(enableMemory = true)))
        assertEquals("sharing the lead's memory stays so", SubAgentTemplates.MEMORY_SHARED, shared.memory)
        val own = Assistant(name = "Coder")
        val linkedToOwn = SubAgentProfile(name = "Dev", systemPrompt = "x", linkedAssistantId = own.id)
        assertEquals(linkedToOwn, SubAgentRosterOps.draftOf(linkedToOwn, listOf(lead, own)))
    }

    @Test
    fun `a seat's member holds none of the lead's headers, and an edit keeps its own as they are`() {
        // B9b fix round 4: a lead's headers (his proxy's key) reach a member at request time, on the
        // lead's provider only; a copy in the member would go wherever its model moves.
        val key = CustomHeader("X-Proxy-Key", "proxy-key")
        val ownHeader = CustomHeader("X-Team", "red")
        val keyed = lead.copy(customHeaders = listOf(key))
        val seat = SubAgentProfile(name = "Scout")

        val made = SubAgentRosterOps.saveCrewSeat(settings(keyed), keyed.id, seat)!!

        val memberId = CrewIds.member(keyed.id.toString(), seat.id)
        assertEquals("no copy of the lead's key", emptyList<CustomHeader>(), made.assistants.single { it.id == memberId }.customHeaders)
        val withOwn = made.copy(assistants = made.assistants.map { if (it.id == memberId) it.copy(customHeaders = listOf(ownHeader)) else it })
        val opened = SubAgentRosterOps.draftOf(withOwn.seatsOf(keyed.id).single(), withOwn.assistants)
        val edited = SubAgentRosterOps.saveCrewSeat(withOwn, keyed.id, opened.copy(modelId = Uuid.random()), opened)!!
        assertEquals("his own header stays, wherever its model goes", listOf(ownHeader), edited.assistants.single { it.id == memberId }.customHeaders)
    }
}

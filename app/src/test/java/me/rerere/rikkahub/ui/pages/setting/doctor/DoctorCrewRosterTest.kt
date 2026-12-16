package me.rerere.rikkahub.ui.pages.setting.doctor

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.subagent.SubAgentProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * B7c - the Doctor's one "Crew" row (it replaces the shared-library row and the per-assistant team
 * row). A model that is gone, a seat that runs as a deleted assistant, or two crew members with one
 * name on a crew fail only when they are sent work: Doctor names them first. Crew members no seat
 * links to any more are listed for tidying, and hidden members never count as assistants a tool
 * is on for.
 */
class DoctorCrewRosterTest {

    private val chatModel = Model(id = Uuid.random(), modelId = "gpt-4o", displayName = "GPT-4o", type = ModelType.CHAT)
    private val providers = listOf(ProviderSetting.OpenAI(name = "OpenAI", enabled = true, models = listOf(chatModel)))
    private val coder = Assistant(id = Uuid.random(), name = "Coder")

    private fun member(name: String, model: Uuid? = chatModel.id) =
        Assistant(id = Uuid.random(), name = name, chatModelId = model, tags = listOf(CREW_MEMBERS_TAG_ID))

    @Test
    fun `a healthy crew reports nothing`() {
        val scout = member("Scout")
        val writer = member("Writer", model = null)
        val main = Assistant(
            name = "Main",
            subAgents = listOf(
                SubAgentProfile(name = "Scout", linkedAssistantId = scout.id),
                SubAgentProfile(name = "Writer", modelId = chatModel.id, linkedAssistantId = writer.id),
                SubAgentProfile(name = "Dev", linkedAssistantId = coder.id),
            ),
        )

        val status = crewRosterStatus(listOf(main, coder, scout, writer), providers)

        assertEquals(3, status.seats)
        assertEquals(2, status.members)
        assertTrue(status.missingModel.isEmpty())
        assertTrue(status.danglingLink.isEmpty())
        assertTrue(status.duplicateNames.isEmpty())
        assertTrue(status.onNoCrew.isEmpty())
    }

    @Test
    fun `a seat's model or its crew member's own model that no longer exists is named with its lead`() {
        val scout = member("Scout", model = Uuid.random())
        val main = Assistant(
            name = "Main",
            subAgents = listOf(
                SubAgentProfile(name = "Scout", linkedAssistantId = scout.id),
                SubAgentProfile(name = "Quant", modelId = Uuid.random()),
            ),
        )

        val status = crewRosterStatus(listOf(main, scout), providers)

        assertEquals(listOf("Main › Scout", "Main › Quant"), status.missingModel)
        assertTrue(status.danglingLink.isEmpty())
    }

    @Test
    fun `a seat override that resolves wins over a member model that is gone`() {
        val scout = member("Scout", model = Uuid.random())
        val main = Assistant(name = "Main", subAgents = listOf(SubAgentProfile(name = "Scout", modelId = chatModel.id, linkedAssistantId = scout.id)))

        assertTrue(crewRosterStatus(listOf(main, scout), providers).missingModel.isEmpty())
    }

    @Test
    fun `a seat that runs as a deleted assistant is named`() {
        val main = Assistant(
            name = "Main",
            subAgents = listOf(
                SubAgentProfile(name = "Dev", linkedAssistantId = Uuid.random()),
                SubAgentProfile(name = "Ok", linkedAssistantId = coder.id),
            ),
        )

        val status = crewRosterStatus(listOf(main, coder), providers)

        assertEquals(listOf("Main › Dev"), status.danglingLink)
        assertTrue(status.missingModel.isEmpty())
    }

    @Test
    fun `two crew members with one name on a crew are named once`() {
        val main = Assistant(
            name = "Main",
            subAgents = listOf(SubAgentProfile(name = "Scout"), SubAgentProfile(name = " scout "), SubAgentProfile(name = "Ward")),
        )
        val other = Assistant(name = "Other", subAgents = listOf(SubAgentProfile(name = "Scout")))

        assertEquals(listOf("Main › Scout"), crewRosterStatus(listOf(main, other), providers).duplicateNames)
    }

    @Test
    fun `crew members no seat links to are listed, and blank names read as unnamed`() {
        val kept = member("Kept")
        val left = member("")
        val first = Assistant(name = "", subAgents = listOf(SubAgentProfile(name = "", linkedAssistantId = kept.id, modelId = Uuid.random())))

        val status = crewRosterStatus(listOf(first, kept, left), providers, unnamed = "Unnamed")

        assertEquals(listOf("Unnamed"), status.onNoCrew)
        assertEquals(listOf("Unnamed › Unnamed"), status.missingModel)
    }

    @Test
    fun `no crew at all has nothing to count`() {
        val status = crewRosterStatus(listOf(Assistant(name = "Main"), coder), providers)

        assertEquals(0, status.seats)
        assertEquals(0, status.members)
    }

    @Test
    fun `a tool group's assistants never count hidden crew members`() {
        val lead = Assistant(name = "Lead", localTools = listOf(LocalToolOption.SubAgents))
        val scout = member("Scout").copy(localTools = listOf(LocalToolOption.SubAgents))

        assertEquals(listOf(lead), toolUsersOf(LocalToolOption.SubAgents, listOf(lead, scout)))
    }

    @Test
    fun `a tool group is on only where an assistant he chats with has it, and the count leaves members out`() {
        val lead = Assistant(name = "Lead")
        val scout = member("Scout").copy(localTools = listOf(LocalToolOption.SubAgents))

        assertFalse("a member's copy alone does not switch the group on", toolGroupOn(LocalToolOption.SubAgents, listOf(lead, scout)))
        assertTrue(toolGroupOn(LocalToolOption.SubAgents, listOf(lead.copy(localTools = listOf(LocalToolOption.SubAgents)), scout)))
        assertEquals(1, assistantCountOf(listOf(lead, scout)))
    }
}

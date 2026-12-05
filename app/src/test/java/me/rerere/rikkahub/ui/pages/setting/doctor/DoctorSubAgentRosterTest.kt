package me.rerere.rikkahub.ui.pages.setting.doctor

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.subagent.SubAgentProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * The "assistant.subagent_rosters" row: a sub-agent on an assistant's own team whose model is gone,
 * or that is linked to an assistant he deleted, only fails when it is sent work. Doctor names it first.
 */
class DoctorSubAgentRosterTest {

    private val chatModel = Model(id = Uuid.random(), modelId = "gpt-4o", displayName = "GPT-4o", type = ModelType.CHAT)
    private val providers = listOf(ProviderSetting.OpenAI(name = "OpenAI", enabled = true, models = listOf(chatModel)))
    private val coder = Assistant(id = Uuid.random(), name = "Coder")

    @Test
    fun `a healthy team reports nothing`() {
        val main = Assistant(
            name = "Main",
            subAgents = listOf(
                SubAgentProfile(name = "Scout"),
                SubAgentProfile(name = "Writer", modelId = chatModel.id),
                SubAgentProfile(name = "Dev", linkedAssistantId = coder.id),
            ),
        )

        val status = subAgentRosterStatus(listOf(main, coder), providers)

        assertEquals(3, status.total)
        assertTrue(status.missingModel.isEmpty())
        assertTrue(status.danglingLink.isEmpty())
    }

    @Test
    fun `a roster model that no longer exists is named with its assistant`() {
        val main = Assistant(name = "Main", subAgents = listOf(SubAgentProfile(name = "Scout", modelId = Uuid.random())))

        val status = subAgentRosterStatus(listOf(main), providers)

        assertEquals(listOf("Main › Scout"), status.missingModel)
        assertTrue(status.danglingLink.isEmpty())
    }

    @Test
    fun `a link to a deleted assistant is named`() {
        val main = Assistant(
            name = "Main",
            subAgents = listOf(
                SubAgentProfile(name = "Dev", linkedAssistantId = Uuid.random()),
                SubAgentProfile(name = "Ok", linkedAssistantId = coder.id),
            ),
        )

        val status = subAgentRosterStatus(listOf(main, coder), providers)

        assertEquals(listOf("Main › Dev"), status.danglingLink)
        assertTrue(status.missingModel.isEmpty())
    }

    @Test
    fun `blank names read as unnamed and every assistant's team is checked`() {
        val first = Assistant(name = "", subAgents = listOf(SubAgentProfile(name = "", modelId = Uuid.random())))
        val second = Assistant(name = "Second", subAgents = listOf(SubAgentProfile(name = "Gone", linkedAssistantId = Uuid.random())))

        val status = subAgentRosterStatus(listOf(first, second), providers, unnamed = "Unnamed")

        assertEquals(2, status.total)
        assertEquals(listOf("Unnamed › Unnamed"), status.missingModel)
        assertEquals(listOf("Second › Gone"), status.danglingLink)
    }

    @Test
    fun `no rosters means no row content to report`() {
        val status = subAgentRosterStatus(listOf(Assistant(name = "Main"), coder), providers)

        assertEquals(0, status.total)
    }
}

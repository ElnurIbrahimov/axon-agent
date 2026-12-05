package me.rerere.rikkahub.subagent

import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch 4 Team: one of his assistants added to another's roster runs AS itself (its chat's
 * assistant, its instructions, its model, its memory when "own"), except when it shares the
 * lead's memory: then it runs as the lead with its own instructions and model. A link to a
 * deleted assistant fails loudly.
 */
class SubAgentLinkedAssistantTest {

    private val rexModel = Uuid.random()
    private val rex = Assistant(name = "Rex", systemPrompt = "You are Rex, a code reviewer.", chatModelId = rexModel)

    private fun leadWith(memory: String) = Assistant(
        name = "Axon",
        systemPrompt = "You are Axon.",
        subAgents = listOf(
            SubAgentProfile(name = "Rex", linkedAssistantId = rex.id, memory = memory, lessons = listOf("Cite the line")),
        ),
    )

    private fun plan(lead: Assistant, assistants: List<Assistant>): SubAgentOverlay.Result =
        SubAgentOverlay.plan(SubAgentRequest(task = "review this", agentName = "Rex"), lead, emptyList(), assistants, emptyList())

    @Test
    fun `a linked agent with its own memory runs as the linked assistant`() {
        val lead = leadWith("own")
        val plan = (plan(lead, listOf(lead, rex)) as SubAgentOverlay.Result.Ok).plan
        assertEquals(rex.id, plan.childAssistantId)
        assertEquals(rex.id, plan.linkedAssistantId)
        assertNull("its own memory scope: the linked assistant's own setting", plan.memoryEnabled)
        assertNull("its own model, through its own assistant", plan.chatModelId)
        assertTrue(plan.systemPrompt.startsWith("You are Rex, a code reviewer."))
        assertTrue("his lessons still ride along", plan.systemPrompt.contains("- Cite the line"))
    }

    @Test
    fun `a linked agent with no memory runs as itself, memory off`() {
        val lead = leadWith("none")
        val plan = (plan(lead, listOf(lead, rex)) as SubAgentOverlay.Result.Ok).plan
        assertEquals(rex.id, plan.childAssistantId)
        assertEquals(false, plan.memoryEnabled)
    }

    @Test
    fun `a linked agent sharing the lead's memory runs as the lead with its own voice and model`() {
        val lead = leadWith("shared")
        val plan = (plan(lead, listOf(lead, rex)) as SubAgentOverlay.Result.Ok).plan
        assertEquals("the lead's memory scope", lead.id, plan.childAssistantId)
        assertNull(plan.memoryEnabled)
        assertEquals(rexModel, plan.chatModelId)
        assertTrue(plan.systemPrompt.startsWith("You are Rex"))
    }

    @Test
    fun `a link to a deleted assistant fails loudly`() {
        val lead = leadWith("own")
        val failed = plan(lead, listOf(lead)) as SubAgentOverlay.Result.Failed
        assertTrue(failed.message, failed.message.contains("no longer exists"))
    }
}

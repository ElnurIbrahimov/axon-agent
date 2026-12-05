package me.rerere.rikkahub.subagent

import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.CORE_TOOL_NAMES
import me.rerere.rikkahub.data.ai.tools.exposedTools
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch 4 Team: an assistant with a roster of its own can delegate without a tool_search first
 * (the dispatch tool joins its always-visible set); one without a roster still finds the tool
 * through tool_search. The shared core set itself does not grow.
 */
class ToolExposureRosterTest {

    private fun tool(name: String) = Tool(name = name, description = "", execute = { emptyList() })

    private val full = listOf(tool("search_web"), tool("subagent_dispatch"), tool("subagent_get"), tool("set_volume"))

    private fun visible(assistant: Assistant): List<String> =
        exposedTools(
            full = full,
            core = CORE_TOOL_NAMES + SubAgentRoster.coreFor(assistant),
            activated = emptySet(),
            pending = emptySet(),
        ).map { it.name }

    @Test
    fun `a roster assistant sees subagent_dispatch without tool_search`() {
        val lead = Assistant(subAgents = listOf(SubAgentProfile(name = "Scout", description = "web research")))
        assertTrue(visible(lead).contains("subagent_dispatch"))
        assertFalse("only the dispatch tool joins, not its siblings", visible(lead).contains("subagent_get"))
    }

    @Test
    fun `an assistant without a roster does not`() {
        assertFalse(visible(Assistant()).contains("subagent_dispatch"))
        val offOnly = Assistant(subAgents = listOf(SubAgentProfile(name = "Scout", enabled = false)))
        assertFalse("a roster of disabled agents is no roster", visible(offOnly).contains("subagent_dispatch"))
    }

    @Test
    fun `the shared core set is unchanged`() {
        assertFalse(CORE_TOOL_NAMES.contains("subagent_dispatch"))
        assertEquals(listOf("search_web"), visible(Assistant()))
    }
}

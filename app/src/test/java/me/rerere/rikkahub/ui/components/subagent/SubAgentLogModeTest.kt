package me.rerere.rikkahub.ui.components.subagent

import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.subagent.MemberLive
import me.rerere.rikkahub.subagent.SubAgentRun
import me.rerere.rikkahub.subagent.SubAgentStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A sub-agent's own chat opens as a read-only log (a bar instead of the composer): typing into a
 * live child would race the engine's harvest and run under the child's auto-approve.
 */
class SubAgentLogModeTest {

    private fun run(child: String?, label: String = "Scout · papers") = SubAgentRun(
        id = "run-1",
        parentChatId = "parent-1",
        parentAssistantId = "assistant-1",
        label = label,
        task = "Find papers",
        modelId = null,
        tools = null,
        runInBackground = true,
        timeoutSeconds = 300,
        maxTrips = 12,
        status = SubAgentStatus.RUNNING,
        startedAtMs = 1L,
        childConversationId = child,
    )

    @Test
    fun `a registered child run or the engine's title makes a chat a log`() {
        assertTrue(isSubAgentLogChat("c1", "Anything", setOf("c1")))
        assertTrue(isSubAgentLogChat("c9", "[Sub-agent] Scout", emptySet()))
        assertFalse(isSubAgentLogChat("c9", "Trip plans", setOf("c1")))
        assertFalse("the prefix must lead the title", isSubAgentLogChat("c9", "Notes on [Sub-agent] runs", emptySet()))
        assertFalse(isSubAgentLogChat("c9", "", emptySet()))
    }

    @Test
    fun `the log names the agent and the chat it worked for`() {
        val fromRegistry = subAgentLogSource("c1", "renamed by him", listOf(run("c1")), emptyList())!!
        assertEquals("Scout · papers", fromRegistry.agentName)
        assertEquals("parent-1", fromRegistry.parentConversationId)
        assertEquals("run-1", fromRegistry.runId)

        val member = MemberLive(
            runId = "run-1",
            parentConversationId = "parent-live",
            childConversationId = "c1",
            agentName = "Scout",
            state = MemberState.WRITING,
            startedAtMs = 1L,
        )
        val fromLive = subAgentLogSource("c1", "[Sub-agent] papers", listOf(run("c1")), listOf(member))!!
        assertEquals("live state names it first", "Scout", fromLive.agentName)
        assertEquals("parent-live", fromLive.parentConversationId)

        // After a restart nothing is in memory: the title still says it, the parent is unknown.
        val fromTitle = subAgentLogSource("c2", "[Sub-agent] Quant", emptyList(), emptyList())!!
        assertEquals("Quant", fromTitle.agentName)
        assertNull(fromTitle.parentConversationId)

        assertNull("an ordinary chat is not a log", subAgentLogSource("c3", "Trip plans", listOf(run("c1")), listOf(member)))
    }

    @Test
    fun `the agent's name comes from the engine's title`() {
        assertEquals("Scout", agentNameFromTitle("[Sub-agent] Scout"))
        assertEquals("Find the papers on memory", agentNameFromTitle("[Sub-agent]  Find the papers on memory "))
        assertNull(agentNameFromTitle("[Sub-agent] "))
        assertNull(agentNameFromTitle("Scout"))
    }
}

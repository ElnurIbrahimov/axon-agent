package me.rerere.rikkahub.subagent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch 4 Team: a run's ledger row says which chat it worked in, which roster agent it was and
 * which team (and call) it belonged to, so after a process death the run comes back on the right
 * card row as "Interrupted" and its transcript can still be opened.
 */
class SubAgentLedgerMetadataTest {

    private val run = SubAgentRun(
        id = "run-1",
        parentChatId = "chat-1",
        parentAssistantId = "asst-1",
        label = "papers",
        task = "find papers",
        modelId = null,
        tools = null,
        runInBackground = true,
        timeoutSeconds = 300,
        maxTrips = 12,
        status = SubAgentStatus.PENDING,
        startedAtMs = 1L,
        teamId = "call-7",
        agentId = "agent-scout",
        parentToolCallId = "call-7",
    )

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    @Test
    fun `the row carries the agent, the team and the call, and the child chat once it exists`() {
        val opened = SubAgentTeam.ledgerMetadata(run)
        assertEquals("papers", opened.text("label"))
        assertEquals("asst-1", opened.text("parent_assistant_id"))
        assertEquals("agent-scout", opened.text("agent_id"))
        assertEquals("call-7", opened.text("team_id"))
        assertEquals("call-7", opened.text("parent_tool_call_id"))
        assertFalse("no child chat yet", opened.containsKey("child_conversation_id"))

        assertEquals("child-9", SubAgentTeam.childMetadata("child-9").text("child_conversation_id"))
        assertEquals("child-9", SubAgentTeam.ledgerMetadata(run.copy(childConversationId = "child-9")).text("child_conversation_id"))
        val lone = SubAgentTeam.ledgerMetadata(run.copy(teamId = null, agentId = null, parentToolCallId = null))
        assertFalse(lone.containsKey("team_id") || lone.containsKey("agent_id"))
    }

    @Test
    fun `a lost run comes back interrupted with its chat and team`() {
        val metadata = SubAgentTeam.ledgerMetadata(run) + SubAgentTeam.childMetadata("child-9")
        val row = AgentRun(
            id = "ledger-1",
            kind = AgentRunKind.SubAgent.wire,
            domainId = "run-1",
            parentRunId = "chat-1",
            status = AgentRunStatus.process_lost.name,
            createdAtMs = 1_000L,
            updatedAtMs = 2_000L,
            metadataJson = JsonObject(metadata).toString(),
        )
        val recovered = SubAgentRunRecovery.recoveredRun(row)
        assertEquals(SubAgentStatus.CANCELLED, recovered.status)
        assertTrue(recovered.error!!.startsWith("process_lost"))
        assertEquals("chat-1", recovered.parentChatId)
        assertEquals("child-9", recovered.childConversationId)
        assertEquals("call-7", recovered.teamId)
        assertEquals("agent-scout", recovered.agentId)
        assertEquals("call-7", recovered.parentToolCallId)
        assertEquals("papers", recovered.label)
    }

    @Test
    fun `an old row without the new keys still recovers`() {
        val row = AgentRun(
            id = "ledger-2",
            kind = AgentRunKind.SubAgent.wire,
            domainId = "run-2",
            status = AgentRunStatus.process_lost.name,
            createdAtMs = 1_000L,
            updatedAtMs = 2_000L,
            metadataJson = """{"label":"old","parent_assistant_id":"asst-1","run_in_background":false}""",
        )
        val recovered = SubAgentRunRecovery.recoveredRun(row)
        assertEquals("old", recovered.label)
        assertEquals(null, recovered.teamId)
        assertEquals(null, recovered.childConversationId)
        assertFalse(recovered.runInBackground)
    }
}

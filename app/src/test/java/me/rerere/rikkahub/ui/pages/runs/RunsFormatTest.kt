package me.rerere.rikkahub.ui.pages.runs

import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.agentrun.AgentRun
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RunsFormatTest {

    private fun run(
        kind: String,
        domainId: String,
        status: String = "succeeded",
        parentRunId: String? = null,
        metadataJson: String? = null,
        startedAtMs: Long? = null,
        finishedAtMs: Long? = null,
    ) = AgentRun(
        id = "row-1",
        kind = kind,
        domainId = domainId,
        parentRunId = parentRunId,
        status = status,
        createdAtMs = 1_000L,
        updatedAtMs = 2_000L,
        startedAtMs = startedAtMs,
        finishedAtMs = finishedAtMs,
        metadataJson = metadataJson,
    )

    @Test
    fun `label prefers the writer-provided metadata name`() {
        assertEquals(
            "Nightly digest",
            agentRunLabel(run("cron", "job1:1", metadataJson = """{"job_name":"Nightly digest"}""")),
        )
        assertEquals(
            "Research scout",
            agentRunLabel(run("subagent", "sa-1", metadataJson = """{"label":"Research scout"}""")),
        )
        assertEquals(
            "My flow",
            agentRunLabel(run("workflow", "wf-1", metadataJson = """{"name":"My flow"}""")),
        )
        assertNull(agentRunLabel(run("telegram", "conv-1")))
        assertNull(agentRunLabel(run("cron", "job1:1", metadataJson = "not-json")))
    }

    @Test
    fun `stage surfaces from metadata and tolerates garbage`() {
        assertEquals(
            "reading 4 sources",
            agentRunStage(run("research", "r-1", status = "running", metadataJson = """{"stage":"reading 4 sources"}""")),
        )
        assertNull(agentRunStage(run("research", "r-1", status = "running")))
        assertNull(agentRunStage(run("research", "r-1", status = "running", metadataJson = "not-json")))
        assertNull(agentRunStage(run("research", "r-1", status = "running", metadataJson = """{"stage":"  "}""")))
    }

    @Test
    fun `destination maps each kind to its natural screen`() {
        assertEquals(
            Screen.Chat("parent-1"),
            agentRunDestination(run("subagent", "sa-1", parentRunId = "parent-1")),
        )
        assertEquals(
            Screen.ScheduledJobDetail("job1"),
            agentRunDestination(run("cron", "job1:1700000000000")),
        )
        assertEquals(Screen.WorkflowDetail("wf-1"), agentRunDestination(run("workflow", "wf-1")))
        assertEquals(Screen.Chat("conv-1"), agentRunDestination(run("telegram", "conv-1")))
        assertEquals(
            Screen.Chat("conv-9"),
            agentRunDestination(
                run("external_automation", "req-1", metadataJson = """{"conversation_id":"conv-9"}"""),
            ),
        )
        assertNull(agentRunDestination(run("subagent", "sa-2")))
    }

    @Test
    fun `a sub-agent row opens the work it did, not the chat that sent it`() {
        val row = run(
            "subagent",
            "sa-1",
            parentRunId = "parent-1",
            // A nested value (a team's tool list) must not hide the rest of the row.
            metadataJson = """{"label":"Scout","tools_used":["search_web"],"child_conversation_id":"child-7"}""",
        )
        assertEquals(Screen.Chat("child-7"), agentRunDestination(row))
        assertEquals("child-7", subAgentChildConversationId(row))
        assertEquals("Scout", agentRunLabel(row))
        // A blank link, or garbage metadata, falls back to the parent chat.
        assertEquals(
            Screen.Chat("parent-1"),
            agentRunDestination(run("subagent", "sa-1", parentRunId = "parent-1", metadataJson = """{"child_conversation_id":" "}""")),
        )
        assertEquals(
            Screen.Chat("parent-1"),
            agentRunDestination(run("subagent", "sa-1", parentRunId = "parent-1", metadataJson = "not-json")),
        )
        // Only sub-agent rows carry the link.
        assertNull(subAgentChildConversationId(run("research", "r-1", metadataJson = """{"child_conversation_id":"x"}""")))
    }

    @Test
    fun `research rows label by question and open the parent conversation`() {
        assertEquals(
            "How does X work?",
            agentRunLabel(run("research", "r-1", metadataJson = """{"question":"How does X work?","conversation_id":"conv-7"}""")),
        )
        assertEquals(
            Screen.Chat("conv-7"),
            agentRunDestination(run("research", "r-1", metadataJson = """{"question":"q","conversation_id":"conv-7"}""")),
        )
        assertNull(agentRunDestination(run("research", "r-2")))
    }

    @Test
    fun `cancel and rerun eligibility follow kind and status`() {
        assertTrue(canCancelRun(run("subagent", "sa-1", status = "running")))
        assertTrue(canCancelRun(run("subagent", "sa-1", status = "awaiting_approval")))
        assertFalse(canCancelRun(run("subagent", "sa-1", status = "succeeded")))
        // improve-10 M41 - cron fires are cancellable by job id; workflows abort through
        // the engine's cooperative channel.
        assertTrue(canCancelRun(run("cron", "job1:1", status = "running")))
        assertFalse(canCancelRun(run("cron", "job1:1", status = "succeeded")))
        assertTrue(canCancelRun(run("workflow", "wf-1", status = "running")))
        assertFalse(canCancelRun(run("workflow", "wf-1", status = "failed")))
        assertTrue(canRerunRun(run("cron", "job1:1", status = "failed")))
        assertFalse(canRerunRun(run("cron", "job1:1", status = "running")))
        assertFalse(canRerunRun(run("workflow", "wf-1", status = "failed")))
    }

    @Test
    fun `elapsed label formats seconds minutes hours`() {
        assertEquals("0s", elapsedLabel(1_000L, 1_000L))
        assertEquals("12s", elapsedLabel(0L, 12_400L))
        assertEquals("3m 4s", elapsedLabel(0L, 184_000L))
        assertEquals("1h 2m", elapsedLabel(0L, 3_720_000L))
        assertEquals("5s", elapsedLabel(0L, null, nowMs = 5_000L))
    }

    @Test
    fun `token counts format compactly`() {
        assertEquals("999", formatTokenCount(999))
        assertEquals("1.5K", formatTokenCount(1_500))
        // dig 05 F16 - one decimal from 1K up; 9999 rounds honestly to 10.0K.
        assertEquals("10.0K", formatTokenCount(9_999))
        assertEquals("10.0K", formatTokenCount(10_000))
        assertEquals("12.3K", formatTokenCount(12_345))
        assertEquals("1.2M", formatTokenCount(1_234_567))
    }

    @Test
    fun `research rows are cancellable while live and attached to a conversation`() {
        // improvement I5.1 - research runs cancel via their owning conversation's
        // generation; without a conversation id there is no handle, so no button.
        assertTrue(
            canCancelRun(
                run("research", "r-1", status = "running", metadataJson = """{"conversation_id":"conv-7"}"""),
            ),
        )
        assertFalse(canCancelRun(run("research", "r-1", status = "running")))
        assertFalse(
            canCancelRun(
                run("research", "r-1", status = "succeeded", metadataJson = """{"conversation_id":"conv-7"}"""),
            ),
        )
    }

    @Test
    fun `elapsed end bound freezes terminal rows without a finish time`() {
        assertNull(elapsedEndMs(run("cron", "job1:1", status = "running")))
        assertEquals(9_000L, elapsedEndMs(run("cron", "job1:1", status = "failed", finishedAtMs = 9_000L)))
        // Recovered / swept terminal writers can lack finishedAt - freeze at the last update.
        assertEquals(2_000L, elapsedEndMs(run("cron", "job1:1", status = "process_lost")))
    }
}
package me.rerere.rikkahub.workflow

import me.rerere.rikkahub.workflow.execution.WorkflowEngine
import me.rerere.rikkahub.workflow.ui.stepPhaseFor
import org.junit.Assert.assertEquals
import org.junit.Test

/** SOTA plan 5.1 - HUD step-phase derivation (pure). */
class OperateSessionLogicTest {

    private fun run(status: String, currentIndex: Int) = WorkflowEngine.LiveRun(
        workflowId = "w",
        name = "n",
        startedAtMs = 0L,
        total = 3,
        currentIndex = currentIndex,
        status = status,
        detail = null,
        tools = listOf("a", "b", "c"),
    )

    @Test
    fun `running run marks past done current running rest pending`() {
        val r = run("running", 1)
        assertEquals("done", stepPhaseFor(r, 0))
        assertEquals("running", stepPhaseFor(r, 1))
        assertEquals("pending", stepPhaseFor(r, 2))
    }

    @Test
    fun `terminal statuses mark the current step`() {
        assertEquals("failed", stepPhaseFor(run("failed", 1), 1))
        assertEquals("aborted", stepPhaseFor(run("aborted", 0), 0))
        assertEquals("done", stepPhaseFor(run("success", 2), 0))
        assertEquals("done", stepPhaseFor(run("success", 2), 2))
    }
}

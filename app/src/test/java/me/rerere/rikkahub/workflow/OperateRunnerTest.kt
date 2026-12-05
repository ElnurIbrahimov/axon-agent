package me.rerere.rikkahub.workflow

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.workflow.execution.WorkflowActionRunner
import me.rerere.rikkahub.workflow.model.WorkflowAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA plan 5.1 - the step observer: boundary notifications in order, cooperative abort
 * before the next step, and failure attribution. Pure JVM (real runner + fake tools).
 */
class OperateRunnerTest {

    // Audit 2026-10-18 P0.1 - the runner enforces the default-deny unattended policy, so
    // fake tools must use a classified, unattended-allowed name (a read tool).
    private fun echoTool(name: String = "get_time_info", fail: Boolean = false) = Tool(
        name = name,
        description = "",
        execute = {
            if (fail) error("boom") else listOf(UIMessagePart.Text("ok"))
        },
    )

    private fun action(tool: String) = WorkflowAction(tool = tool, args = buildJsonObject {}, timeoutSeconds = 5)

    @Test
    fun `observer sees started then succeeded per step`() = runBlocking {
        val events = mutableListOf<String>()
        val result = WorkflowActionRunner().run(
            actions = listOf(action("get_time_info"), action("get_time_info")),
            availableTools = listOf(echoTool()),
        ) { update ->
            events += "${update.index}:${update.phase}"
            true
        }
        assertTrue(result.success)
        assertEquals(listOf("0:STARTED", "0:SUCCEEDED", "1:STARTED", "1:SUCCEEDED"), events)
    }

    @Test
    fun `abort before the second step stops the run`() = runBlocking {
        var executed = 0
        val tool = Tool(name = "get_time_info", description = "", execute = { executed++; listOf(UIMessagePart.Text("ok")) })
        val result = WorkflowActionRunner().run(
            actions = listOf(action("get_time_info"), action("get_time_info")),
            availableTools = listOf(tool),
        ) { update ->
            update.index == 0
        }
        assertFalse(result.success)
        assertEquals(WorkflowActionRunner.ABORTED_ERROR, result.error)
        assertEquals(1, executed)
    }

    @Test
    fun `a throwing tool reports the failing step`() = runBlocking {
        val events = mutableListOf<String>()
        val result = WorkflowActionRunner().run(
            actions = listOf(action("get_time_info")),
            availableTools = listOf(echoTool(name = "get_time_info", fail = true)),
        ) { update ->
            events += "${update.index}:${update.phase}"
            true
        }
        assertFalse(result.success)
        assertEquals(listOf("0:STARTED", "0:FAILED"), events)
        assertTrue(result.error.orEmpty().contains("action 0"))
    }
}

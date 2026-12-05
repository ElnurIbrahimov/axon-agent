package me.rerere.rikkahub.workflow.execution

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.workflow.model.WorkflowAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 12 — workflow action runner ALWAYS routes through HardlineCommandGuard, regardless
 * of headless mode. The classic `rm -rf /` smoke test, plus a couple of nearby surface
 * checks (unknown tool, plain success path, per-action timeout).
 */
class HardlineInWorkflowTest {

    private val toastTool = Tool(
        name = "show_toast",
        description = "show",
        parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
        execute = { listOf(UIMessagePart.Text("ok")) },
    )

    private val termuxTool = Tool(
        name = "termux_run_command",
        description = "shell",
        parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
        execute = { listOf(UIMessagePart.Text("ran")) },
    )

    @Test fun `rm -rf root blocked by hardline`() = runBlocking {
        val runner = WorkflowActionRunner()
        val actions = listOf(
            WorkflowAction(
                tool = "termux_run_command",
                args = buildJsonObject { put("command", "rm -rf /") },
                timeoutSeconds = 10,
            ),
        )
        val result = runner.run(actions, listOf(termuxTool))
        assertFalse("rm -rf / must not succeed", result.success)
        assertTrue(
            "expected hardline error, got ${result.error}",
            result.error?.contains("hardline", ignoreCase = true) == true,
        )
    }

    @Test fun `unknown tool short-circuits`() = runBlocking {
        val runner = WorkflowActionRunner()
        val actions = listOf(
            WorkflowAction(tool = "format_disk", args = buildJsonObject {}, timeoutSeconds = 10),
        )
        val result = runner.run(actions, listOf(toastTool))
        assertFalse(result.success)
        assertTrue(result.error?.contains("unknown_tool") == true)
    }

    @Test fun `clean toast action succeeds`() = runBlocking {
        val runner = WorkflowActionRunner()
        val actions = listOf(
            WorkflowAction(tool = "show_toast", args = buildJsonObject { put("text", "hi") }, timeoutSeconds = 10),
        )
        val result = runner.run(actions, listOf(toastTool))
        assertTrue("expected success: ${result.error}", result.success)
    }

    @Test fun `aborts on first failure leaves later actions un-run`() = runBlocking {
        var lateExecuted = false
        val lateTool = Tool(
            name = "late_tool",
            description = "",
            parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
            execute = { lateExecuted = true; listOf(UIMessagePart.Text("late")) },
        )
        val runner = WorkflowActionRunner()
        val actions = listOf(
            WorkflowAction(tool = "format_disk", args = buildJsonObject {}, timeoutSeconds = 10),
            WorkflowAction(tool = "late_tool", args = buildJsonObject {}, timeoutSeconds = 10),
        )
        val result = runner.run(actions, listOf(lateTool))
        assertFalse(result.success)
        assertFalse("late tool must NOT have executed after the early failure", lateExecuted)
    }

    @Test fun `unattended-forbidden tools are refused in workflows`() = runBlocking {
        var executed = false
        val ssh = Tool(
            name = "ssh_exec",
            description = "",
            parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
            execute = { executed = true; listOf(UIMessagePart.Text("ok")) },
        )
        val runner = WorkflowActionRunner()
        val actions = listOf(
            WorkflowAction(
                tool = "ssh_exec",
                args = buildJsonObject { put("command", "uname -a") },
                timeoutSeconds = 10,
            ),
        )
        val result = runner.run(actions, listOf(ssh))
        assertFalse("ssh_exec must be refused in a workflow even when not hardline", result.success)
        assertTrue(
            "expected unattended_forbidden error, got ${result.error}",
            result.error?.contains("unattended_forbidden") == true,
        )
        assertFalse("tool must not have executed", executed)
    }

    @Test fun `automation-authoring tools are refused in workflows`() = runBlocking {
        val schedule = Tool(
            name = "schedule_job",
            description = "",
            parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
            execute = { listOf(UIMessagePart.Text("scheduled")) },
        )
        val runner = WorkflowActionRunner()
        val actions = listOf(
            WorkflowAction(tool = "schedule_job", args = buildJsonObject {}, timeoutSeconds = 10),
        )
        val result = runner.run(actions, listOf(schedule))
        assertFalse("schedule_job must not run in a workflow", result.success)
        assertTrue(
            "expected unattended_forbidden error, got ${result.error}",
            result.error?.contains("unattended_forbidden") == true,
        )
    }

    @Test fun `run_js is refused in workflows`() = runBlocking {
        val runJs = Tool(
            name = "run_js",
            description = "",
            parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
            execute = { listOf(UIMessagePart.Text("ran")) },
        )
        val runner = WorkflowActionRunner()
        val actions = listOf(
            WorkflowAction(tool = "run_js", args = buildJsonObject {}, timeoutSeconds = 10),
        )
        val result = runner.run(actions, listOf(runJs))
        assertFalse("run_js must not run in a workflow", result.success)
        assertTrue(
            "run_js is both NO_ALWAYS_ALLOW and UNATTENDED_FORBIDDEN; the workflow label " +
                "prefers the per-call tier (got ${result.error})",
            result.error?.contains("per_call_consent_required") == true,
        )
    }

    @Test fun `per-call-consent tools are refused in workflows`() = runBlocking {
        var executed = false
        val evalTool = Tool(
            name = "eval_javascript",
            description = "",
            parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
            execute = { executed = true; listOf(UIMessagePart.Text("ran")) },
        )
        val runner = WorkflowActionRunner()
        val actions = listOf(
            WorkflowAction(tool = "eval_javascript", args = buildJsonObject {}, timeoutSeconds = 10),
        )
        val result = runner.run(actions, listOf(evalTool))
        assertFalse("eval_javascript must not run in a workflow", result.success)
        assertTrue(
            "expected per-call-consent error, got ${result.error}",
            result.error?.contains("per_call_consent") == true,
        )
        assertFalse("tool must not have executed", executed)
    }
}

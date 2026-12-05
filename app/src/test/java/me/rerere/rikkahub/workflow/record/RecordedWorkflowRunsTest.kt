package me.rerere.rikkahub.workflow.record

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.workflow.model.RecordedGrant
import me.rerere.rikkahub.workflow.model.WorkflowAction
import me.rerere.rikkahub.workflow.model.recordedActionsHash
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-25 0.1 - teach-by-demonstration used to be dead on arrival.
 *
 * `RecordedWorkflowCompiler` emits `launch_app`, `click_node`, `set_text` and `scroll`; all four are
 * UNATTENDED_FORBIDDEN, so the engine refused every recorded workflow at action 0 with
 * `unattended_forbidden`. The compiler's own test only asserted the strings it emits, so nothing
 * ever noticed that the produced workflow could not run.
 *
 * The fix adds a create-time grant bound to the exact action list. These cases pin the decision
 * function the engine now calls, including the tamper case that makes the grant safe.
 */
class RecordedWorkflowRunsTest {

    private fun action(tool: String, args: String = "{}") = WorkflowAction(
        tool = tool,
        args = kotlinx.serialization.json.Json.parseToJsonElement(args)
            as kotlinx.serialization.json.JsonObject,
    )

    private fun grantFor(actions: List<WorkflowAction>) = RecordedGrant(
        tools = actions.map { it.tool }.distinct(),
        actionsHash = recordedActionsHash(actions),
    )

    @Test
    fun `the compiler stamps a grant covering exactly the actions it emitted`() {
        val recorded = listOf(
            ScreenRecorder.RecordedEvent(kind = ScreenRecorder.KIND_FOREGROUND, atMs = 0, packageName = "com.example.app"),
            ScreenRecorder.RecordedEvent(kind = ScreenRecorder.KIND_CLICK, atMs = 1_000, by = "text", value = "Send"),
        )
        val compiled = RecordedWorkflowCompiler.compile(
            events = recorded,
            name = "demo",
            authoringAssistantId = null,
            nowMs = 0L,
        ).definition
        assertNotNull("a two-event recording must compile", compiled)
        val grant = compiled!!.recordedGrant
        assertNotNull("the compiled workflow must carry its create-time approval", grant)
        assertTrue("launch_app is covered", "launch_app" in grant!!.tools)
        assertTrue("click_node is covered", "click_node" in grant.tools)
        assertTrue(
            "the grant hash must match the compiled actions",
            grant.actionsHash == recordedActionsHash(compiled.actions),
        )
    }

    @Test
    fun `a recorded tool runs under its grant`() {
        val actions = listOf(action("launch_app", """{"package_name":"com.example.app"}"""))
        val grant = grantFor(actions)
        assertTrue(
            "the four recorded kinds are refused by the unattended default...",
            !ToolApprovalDefaults.allowedUnattended("launch_app"),
        )
        assertTrue(
            "...so the grant is what must allow them",
            ToolApprovalDefaults.allowedInWorkflowAction(
                toolName = "launch_app",
                grant = grant,
                grantedActionsHash = recordedActionsHash(actions),
            ),
        )
    }

    @Test
    fun `editing the actions invalidates the grant`() {
        val approved = listOf(action("click_node", """{"by":"text","value":"Send"}"""))
        val grant = grantFor(approved)
        // The user edits the saved workflow: same tool, different argument.
        val tampered = listOf(action("click_node", """{"by":"text","value":"Delete account"}"""))
        assertFalse(
            "a grant must never cover an action list the user did not review",
            ToolApprovalDefaults.allowedInWorkflowAction(
                toolName = "click_node",
                grant = grant,
                grantedActionsHash = recordedActionsHash(tampered),
            ),
        )
    }

    @Test
    fun `a grant cannot be widened to a forbidden tool`() {
        val actions = listOf(action("shell_execute", """{"command":"rm -rf /"}"""))
        val forged = RecordedGrant(
            tools = listOf("shell_execute"),
            actionsHash = recordedActionsHash(actions),
        )
        assertFalse(
            "only RECORDED_GRANTABLE tools may ever be granted",
            ToolApprovalDefaults.allowedInWorkflowAction(
                toolName = "shell_execute",
                grant = forged,
                grantedActionsHash = recordedActionsHash(actions),
            ),
        )
    }

    @Test
    fun `a workflow with no grant keeps the unattended refusal`() {
        val actions = listOf(action("launch_app", """{"package_name":"com.example.app"}"""))
        assertFalse(
            "authored (non-recorded) workflows must still refuse unattended-forbidden tools",
            ToolApprovalDefaults.allowedInWorkflowAction(
                toolName = "launch_app",
                grant = null,
                grantedActionsHash = recordedActionsHash(actions),
            ),
        )
    }

    @Test
    fun `every recorded tool kind is grantable`() {
        for (tool in listOf("launch_app", "click_node", "set_text", "scroll")) {
            assertTrue("$tool must be grantable", tool in ToolApprovalDefaults.RECORDED_GRANTABLE)
        }
    }

    @Test
    fun `an ordinarily allowed tool needs no grant`() {
        // search_web is unattended-allowed already; the grant must not be required for it.
        val actions = listOf(action("search_web", """{"query":"x"}"""))
        assertTrue(
            ToolApprovalDefaults.allowedInWorkflowAction(
                toolName = "search_web",
                grant = null,
                grantedActionsHash = recordedActionsHash(actions),
            ),
        )
    }
}

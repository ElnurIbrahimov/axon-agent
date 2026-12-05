package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Covers DirectModeActionRunner.run() outcome mapping. The focus is the tool-unavailable
 * path: a direct-mode cron job validates its tool list at creation time, but the assistant's
 * enabled-tools set can change later. When a referenced tool is no longer available at fire
 * time the runner must produce a FAILED outcome whose errorMessage NAMES the missing tool,
 * so the failed run-history row tells the user exactly what to re-enable.
 */
class DirectModeActionRunnerRunTest {

    private fun fakeTool(name: String): Tool = Tool(
        name = name,
        description = "fake",
        execute = { listOf(UIMessagePart.Text("ok")) },
    )

    private fun action(tool: String): DirectModeActionRunner.Action =
        DirectModeActionRunner.Action(tool, JsonObject(emptyMap()))

    @Test
    fun `all tools available yields success`() = runBlocking {
        val runner = DirectModeActionRunner(kotlinx.serialization.json.Json)
        // post_notification is classified and explicitly allowed for direct-mode jobs.
        val seq = runner.run(
            actions = listOf(action("post_notification")),
            availableTools = listOf(fakeTool("post_notification")),
        )
        assertEquals("success", seq.finalOutcome)
        assertNull(seq.errorMessage)
    }

    @Test
    fun `unavailable tool yields failed outcome naming the tool`() = runBlocking {
        val runner = DirectModeActionRunner(kotlinx.serialization.json.Json)
        val seq = runner.run(
            actions = listOf(action("send_notification")),
            availableTools = emptyList(), // tool was disabled after job creation
        )
        assertEquals("failed", seq.finalOutcome)
        val err = requireNotNull(seq.errorMessage)
        assertTrue("error uses the tool_unavailable code", err.contains("tool_unavailable"))
        assertTrue("error names the exact missing tool", err.contains("send_notification"))
        assertTrue("error names the action index", err.contains("action 0"))
    }

    @Test
    fun `unavailable tool in second action is still reported by name`() = runBlocking {
        val runner = DirectModeActionRunner(kotlinx.serialization.json.Json)
        val seq = runner.run(
            actions = listOf(action("get_time_info"), action("send_notification")),
            availableTools = listOf(fakeTool("get_time_info")), // send_notification missing
        )
        assertEquals("failed", seq.finalOutcome)
        val err = requireNotNull(seq.errorMessage)
        assertTrue("error names the missing tool", err.contains("send_notification"))
        assertTrue("error uses the tool_unavailable code", err.contains("tool_unavailable"))
        assertTrue("error points at action index 1", err.contains("action 1"))
    }

    /**
     * A cancelled tool must unwind the run as a real cancellation, not get turned into a
     * `failed` SequenceResult. WorkflowActionRunner already re-throws CancellationException
     * for this exact reason (see its `run()`); DirectModeActionRunner did not.
     */
    @Test
    fun `cancellation from a tool propagates instead of becoming a Failed outcome`() = runBlocking {
        val runner = DirectModeActionRunner(kotlinx.serialization.json.Json)
        val cancellingTool = Tool(
            name = "post_notification",
            description = "fake",
            execute = { throw CancellationException("run cancelled") },
        )
        var caught: CancellationException? = null
        try {
            runner.run(actions = listOf(action("post_notification")), availableTools = listOf(cancellingTool))
            fail("expected CancellationException to propagate, not be swallowed into a SequenceResult")
        } catch (c: CancellationException) {
            caught = c
        }
        assertTrue("must be the real CancellationException, not a converted Failed step", caught != null)
    }

    @Test
    fun `unattended-forbidden tool is refused before lookup`() = runBlocking {
        val runner = DirectModeActionRunner(kotlinx.serialization.json.Json)
        val seq = runner.run(
            actions = listOf(action("termux_run_command")),
            availableTools = emptyList(), // refusal must not depend on the tool being enabled
        )
        assertEquals("failed", seq.finalOutcome)
        val err = requireNotNull(seq.errorMessage)
        assertTrue("error uses the unattended_forbidden code", err.contains("unattended_forbidden"))
        assertTrue("error names the tool", err.contains("termux_run_command"))
        assertTrue("error points at action index 0", err.contains("action 0"))
    }

    @Test
    fun directModeActionRunsWhenPinned() = runBlocking {
        val runner = DirectModeActionRunner(kotlinx.serialization.json.Json)
        val uptime = DirectModeActionRunner.Action(
            "termux_run_command",
            kotlinx.serialization.json.Json.parseToJsonElement("""{"command":"uptime"}""") as JsonObject,
        )
        val pinned = setOf(me.rerere.rikkahub.data.ai.canonicalToolSignature("termux_run_command", """{"command":"uptime"}"""))

        val ran = runner.run(listOf(uptime), listOf(fakeTool("termux_run_command")), pinnedCalls = pinned)
        assertEquals("the pinned action runs", "success", ran.finalOutcome)

        val other = DirectModeActionRunner.Action(
            "termux_run_command",
            kotlinx.serialization.json.Json.parseToJsonElement("""{"command":"uptime -p"}""") as JsonObject,
        )
        val refused = runner.run(listOf(other), listOf(fakeTool("termux_run_command")), pinnedCalls = pinned)
        assertEquals("a different command is not pinned", "failed", refused.finalOutcome)
        assertTrue(requireNotNull(refused.errorMessage).contains("unattended_forbidden"))

        val read = runner.run(listOf(action("list_sms_inbox")), listOf(fakeTool("list_sms_inbox")), pinnedReads = setOf("list_sms_inbox"))
        assertEquals("a pinned read runs with any arguments", "success", read.finalOutcome)
    }

    @Test
    fun `per-call-consent tool is refused even when available`() = runBlocking {
        val runner = DirectModeActionRunner(kotlinx.serialization.json.Json)
        val seq = runner.run(
            actions = listOf(action("eval_javascript")),
            availableTools = listOf(fakeTool("eval_javascript")),
        )
        assertEquals("failed", seq.finalOutcome)
        val err = requireNotNull(seq.errorMessage)
        assertTrue("error uses the per-call-consent code", err.contains("per_call_consent_required"))
        assertTrue("error names the tool", err.contains("eval_javascript"))
    }

    @Test
    fun `approval-gated non-forbidden tools still run unattended`() = runBlocking {
        // ALWAYS_ASK membership alone must not block unattended execution — only the
        // NO_ALWAYS_ALLOW + UNATTENDED_FORBIDDEN tiers do. read_file is approval-gated
        // interactively yet remains permitted in unattended flows (job authorisation
        // covers the read surface; the 2026-10-03 pass locked mutations, not reads).
        val runner = DirectModeActionRunner(kotlinx.serialization.json.Json)
        val seq = runner.run(
            actions = listOf(action("read_file")),
            availableTools = listOf(fakeTool("read_file")),
        )
        assertEquals("success", seq.finalOutcome)
    }

    @Test
    fun `a tool that answers with an error envelope fails the run`() = runBlocking {
        // Tools report most failures as {"error": ...} instead of throwing, and the runner only
        // treated a throw as a failure: a quota error or a refused send counted as success.
        val failing = Tool(
            name = "post_notification",
            description = "fake",
            execute = { listOf(UIMessagePart.Text("""{"error":"quota_exceeded","detail":"daily limit reached"}""")) },
        )
        val seq = DirectModeActionRunner(kotlinx.serialization.json.Json).run(
            actions = listOf(action("post_notification")),
            availableTools = listOf(failing),
        )
        assertEquals("failed", seq.finalOutcome)
        assertTrue(requireNotNull(seq.errorMessage).contains("quota_exceeded"))
    }
}

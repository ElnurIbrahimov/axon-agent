package me.rerere.rikkahub.automation

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.DenialSource
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.STOP_REASON_CANCELLED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

/**
 * Pure-logic tests for the External Automation dispatcher's prompt-extraction helper.
 *
 * Integration tests for [ExternalAutomationDispatcher.dispatchTask] would require a fake
 * ChatService + AppScope + ConversationRepository graph; same situation as Phase 10's MCP
 * tests. The non-trivial logic in v1 — prompt extraction precedence, base64 decoding,
 * trim semantics, action/extra constants — is covered here.
 *
 * Tests use [java.util.Base64] (JDK-builtin, JVM-native) rather than [android.util.Base64]
 * so they execute in the standard `:app:testDebugUnitTest` task without Robolectric.
 */
class ExternalAutomationDispatcherTest {

    @Test fun `extractPromptStrings prefers raw string when both keys present`() {
        val out = ExternalAutomationDispatcher.extractPromptStrings(
            raw = "raw form wins",
            base64Encoded = Base64.getEncoder().encodeToString("base64 form".toByteArray()),
        )
        assertEquals("raw form wins", out)
    }

    @Test fun `extractPromptStrings decodes base64 when raw is missing`() {
        val encoded = Base64.getEncoder().encodeToString("hello world".toByteArray())
        assertEquals("hello world", ExternalAutomationDispatcher.extractPromptStrings(null, encoded))
    }

    @Test fun `extractPromptStrings accepts URL_SAFE base64`() {
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString("test".toByteArray())
        assertEquals("test", ExternalAutomationDispatcher.extractPromptStrings(null, encoded))
    }

    @Test fun `extractPromptStrings returns null when both null`() {
        assertNull(ExternalAutomationDispatcher.extractPromptStrings(null, null))
    }

    @Test fun `extractPromptStrings skips blank raw and falls through to base64`() {
        val encoded = Base64.getEncoder().encodeToString("non blank".toByteArray())
        assertEquals("non blank", ExternalAutomationDispatcher.extractPromptStrings("", encoded))
    }

    @Test fun `extractPromptStrings returns null when both empty`() {
        assertNull(ExternalAutomationDispatcher.extractPromptStrings("", ""))
    }

    @Test fun `extractPromptStrings with corrupt base64 returns null`() {
        // L12-04 - the previous body asserted only "no exception escaped" (a test that
        // cannot fail). Pin the actual contract: both decoders reject the input.
        assertNull(ExternalAutomationDispatcher.extractPromptStrings(null, "not-base64!@#$%^&*"))
    }

    @Test fun `action constants match spec strings exactly`() {
        // Spec lists these as the canonical exported intent actions; downstream automation
        // tools encode them by hand so any drift breaks every existing Tasker macro.
        assertEquals("me.rerere.rikkahub.RUN_TASK", ExternalAutomationDispatcher.ACTION_RUN_TASK)
        assertEquals("me.rerere.rikkahub.RUN_CHAT", ExternalAutomationDispatcher.ACTION_RUN_CHAT)
    }

    @Test fun `extra constants match spec strings exactly`() {
        assertEquals("task", ExternalAutomationDispatcher.EXTRA_TASK)
        assertEquals("task_b64", ExternalAutomationDispatcher.EXTRA_TASK_B64)
        assertEquals("chat", ExternalAutomationDispatcher.EXTRA_CHAT)
        assertEquals("chat_b64", ExternalAutomationDispatcher.EXTRA_CHAT_B64)
        assertEquals("request_id", ExternalAutomationDispatcher.EXTRA_REQUEST_ID)
        assertEquals("return_action", ExternalAutomationDispatcher.EXTRA_RETURN_ACTION)
        assertEquals("return_package", ExternalAutomationDispatcher.EXTRA_RETURN_PACKAGE)
        assertEquals("token", ExternalAutomationDispatcher.EXTRA_TOKEN)
        assertEquals("status", ExternalAutomationDispatcher.EXTRA_STATUS)
        assertEquals("message", ExternalAutomationDispatcher.EXTRA_MESSAGE)
    }

    // ---- the terminal callback a Tasker caller gets ----

    private val ask = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("tidy my downloads")))

    private fun reply(vararg parts: UIMessagePart, stopReason: String? = null) =
        UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList(), stopReason = stopReason)

    private fun denied(name: String, state: ToolApprovalState.Denied) =
        UIMessagePart.Tool(toolCallId = "call-$name", toolName = name, input = "{}", approvalState = state)

    @Test fun `the wire values are the documented ones`() {
        assertEquals("completed", ExternalRunEnd.COMPLETED.wire)
        assertEquals("cancelled", ExternalRunEnd.CANCELLED.wire)
        assertEquals("blocked", ExternalRunEnd.BLOCKED.wire)
    }

    @Test fun `a stopped run reports cancelled`() {
        val end = externalRunEnd(listOf(ask, reply(UIMessagePart.Text("Working…"), stopReason = STOP_REASON_CANCELLED)))
        assertEquals(ExternalRunEnd.CANCELLED to "cancelled", end)
    }

    @Test fun `a run whose tool the safety floor or the unattended rule refused reports blocked`() {
        val floor = externalRunEnd(
            listOf(
                ask,
                reply(
                    denied("termux_run_command", ToolApprovalState.Denied("blocked by safety floor: rm -rf /", DenialSource.SAFETY_FLOOR)),
                    UIMessagePart.Text("I could not run that."),
                ),
            ),
        )
        assertEquals(ExternalRunEnd.BLOCKED, floor.first)
        assertEquals("blocked: termux_run_command", floor.second)
        // A row stored before the source field existed is recognised by its reason text.
        val unattended = externalRunEnd(
            listOf(ask, reply(denied("send_sms", ToolApprovalState.Denied("This tool cannot run in an unattended run."))))
        )
        assertEquals(ExternalRunEnd.BLOCKED to "blocked: send_sms", unattended)
    }

    @Test fun `a finished run reports completed even with a tool he declined`() {
        val end = externalRunEnd(
            listOf(
                ask,
                reply(denied("delete_file", ToolApprovalState.Denied("no", DenialSource.USER)), UIMessagePart.Text("Left it.")),
            ),
        )
        assertEquals(ExternalRunEnd.COMPLETED to null, end)
        assertEquals(ExternalRunEnd.COMPLETED to null, externalRunEnd(listOf(ask, reply(UIMessagePart.Text("Done.")))))
    }
}

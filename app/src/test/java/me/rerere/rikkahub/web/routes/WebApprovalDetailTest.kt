package me.rerere.rikkahub.web.routes

import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.web.DeviceConfirmationGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The phone confirmation for a web approval names the exact call, so one tap approves one call. */
class WebApprovalDetailTest {

    private fun tool(id: String, name: String, input: String) =
        UIMessagePart.Tool(toolCallId = id, toolName = name, input = input, approvalState = ToolApprovalState.Pending)

    @Test
    fun `a Termux call names its first line and how many more follow`() {
        val detail = webApprovalDetail(tool("call_000abc123", "termux_run_command", """{"command":"cd ~/x\nmake\nmake install"}"""))
        assertEquals("termux_run_command #abc123: cd ~/x (+2 lines)", detail)
    }

    @Test
    fun `a workspace command names its first line too`() {
        assertEquals(
            "workspace_shell #abc123: ls -la",
            webApprovalDetail(tool("call_000abc123", "workspace_shell", """{"command":"ls -la"}""")),
        )
    }

    @Test
    fun `a long first line is clipped but the line count survives`() {
        val detail = webApprovalDetail(
            tool("call_1", "termux_run_command", """{"command":"echo ${"y".repeat(300)}\nrm x"}"""),
        )
        assertTrue(detail.length <= 160)
        assertTrue(detail.endsWith("… (+1 lines)"))
    }

    @Test
    fun `other tools are named with their call`() {
        assertEquals("send_sms #id-777", webApprovalDetail(tool("id-777", "send_sms", """{"to":"1"}""")))
    }

    @Test
    fun `an approval given for one call cannot be spent on another call of the same tool`() {
        val gate = DeviceConfirmationGate()
        val callA = tool("call_aaaaaa", "termux_run_command", """{"command":"ls"}""")
        val callB = tool("call_bbbbbb", "termux_run_command", """{"command":"ls"}""")
        val id = gate.request("Approve tool from the web", webApprovalDetail(callA))
        gate.approve(id)

        assertFalse(gate.take(id, gate.bindingOf("Approve tool from the web", webApprovalDetail(callB))))
    }
}

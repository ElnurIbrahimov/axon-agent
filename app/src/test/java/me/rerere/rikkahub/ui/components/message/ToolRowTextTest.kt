package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.DenialSource
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.ui.components.message.tools.humanToolName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Tool rows say what happened in plain words. */
class ToolRowTextTest {

    private fun ran(output: String) = UIMessagePart.Tool(
        toolCallId = "t", toolName = "web_fetch", input = "{}", output = listOf(UIMessagePart.Text(output)),
    )

    @Test
    fun `a failed call shows its reason, a good one shows nothing`() {
        assertEquals("Page not found", toolFailureText(ran("""{"error":"http_404","human_error":"Page not found"}""")))
        assertEquals("timeout: no answer in 30 s", toolFailureText(ran("""{"error":"timeout","detail":"no answer in 30 s"}""")))
        assertNull(toolFailureText(ran("""{"title":"ok"}""")))
        assertNull(toolFailureText(ran("""{"error":null,"title":"ok"}""")))
    }

    @Test
    fun `an app-side failure drops its code and class name`() {
        val denied = ToolApprovalState.Denied(
            "generation_failed: SocketTimeoutException: timeout",
            source = DenialSource.GENERATION_FAILED,
        )
        assertEquals("timeout", displayDenialReason(denied))
        val user = ToolApprovalState.Denied("not now", source = DenialSource.USER)
        assertEquals("not now", displayDenialReason(user))
    }

    @Test
    fun `tool names read as words`() {
        assertEquals("Web search", humanToolName("search_web"))
        assertEquals("Get wifi info", humanToolName("get_wifi_info"))
        assertEquals("Create issue", humanToolName("mcp__github__create_issue"))
    }
}

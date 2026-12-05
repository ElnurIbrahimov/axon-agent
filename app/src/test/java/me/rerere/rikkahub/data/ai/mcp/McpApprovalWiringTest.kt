package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.toolErrorMessage
import me.rerere.rikkahub.data.ai.toolOutputIsError
import me.rerere.rikkahub.data.ai.tools.withApprovalPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An MCP tool's approval is decided where the tool is built (server readOnly declaration,
 * per-tool switch, hardline floor). The final blanket policy then forced every `mcp__` tool back
 * to asking, so the readOnly declaration and the per-tool switch silently did nothing.
 */
class McpApprovalWiringTest {

    private val noArgs = JsonObject(emptyMap())

    @Test
    fun `the final policy keeps an MCP tool's own decision`() {
        val readOnly = Tool(name = "mcp__fs__read_file", description = "", needsApproval = { false }, execute = { emptyList() })
        assertFalse(readOnly.withApprovalPolicy().needsApproval(noArgs))
    }

    @Test
    fun `the final policy still gates every other tool`() {
        val shell = Tool(name = "termux_run_command", description = "", needsApproval = { false }, execute = { emptyList() })
        assertTrue(shell.withApprovalPolicy().needsApproval(noArgs))
    }

    @Test
    fun `a server-reported tool error reads as an error`() {
        // CallToolResult.isError was ignored: telemetry said ok and the model saw plain text.
        val parts = markMcpToolError(listOf(UIMessagePart.Text("file not found")))
        assertTrue(toolOutputIsError(parts))
        assertTrue(parts.toString(), parts.first().toString().contains("file not found"))
    }

    @Test
    fun `an unavailable server answers with an error envelope`() {
        // A disconnected server used to answer "Failed to execute MCP tool: …" as plain text, so
        // the model and the loop read it as a result, not a failure.
        val envelope = mcpUnavailableEnvelope("notes", "client not connected")
        val parts = listOf(UIMessagePart.Text(envelope))
        assertEquals("mcp_unavailable", toolErrorMessage(parts))
        val fields = Json.parseToJsonElement(envelope).jsonObject
        assertEquals("client not connected", fields["detail"]?.jsonPrimitive?.content)
        assertEquals(
            "The MCP server \"notes\" is not connected; tell the owner or try after it reconnects.",
            fields["recovery"]?.jsonPrimitive?.content,
        )
    }
}

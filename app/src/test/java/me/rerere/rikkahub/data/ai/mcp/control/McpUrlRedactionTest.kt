package me.rerere.rikkahub.data.ai.mcp.control

import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T4: mcp_list and mcp_get run with no card, and many hosted MCP servers carry their credential in
 * the URL itself. What the model reads is the URL with its query values, user info and opaque path
 * segments masked; handing that masked URL back to mcp_update keeps the real one.
 */
class McpUrlRedactionTest {

    private fun server(url: String) = McpServerConfig.StreamableHTTPServer(
        id = Uuid.parse("abcd1234-0000-0000-0000-000000000000"),
        commonOptions = McpCommonOptions(name = "tools"),
        url = url,
    )

    @Test
    fun `the listing shows the server's address, never the secret in its URL`() {
        val url = "https://user:PLACEHOLDERPASS@mcp.example.com:8443/s/PLACEHOLDER0123456789abcdef/mcp?api_key=PLACEHOLDERKEY&profile=work"
        val shown = serverViewEnvelope(server(url), null)["url"]!!.jsonPrimitive.content
        listOf("PLACEHOLDERPASS", "PLACEHOLDER0123456789abcdef", "PLACEHOLDERKEY", "work").forEach { secret ->
            assertFalse("$secret leaked: $shown", secret in shown)
        }
        assertTrue(shown, shown.startsWith("https://"))
        assertTrue(shown, "mcp.example.com:8443" in shown)
        assertTrue(shown, shown.contains("/s/") && "/mcp?" in shown)
        assertTrue(shown, "api_key=" in shown)
    }

    @Test
    fun `a plain URL stays readable and an unparseable one is masked whole`() {
        assertEquals("https://mcp.example.com/sse", McpHeaderRedactor.redactUrl("https://mcp.example.com/sse"))
        assertEquals(McpHeaderRedactor.URL_MASK, McpHeaderRedactor.redactUrl("not a url ?token=PLACEHOLDER"))
    }

    @Test
    fun `mcp_update given the masked URL back keeps the stored one`() {
        val stored = "https://mcp.example.com/mcp?token=PLACEHOLDER"
        val masked = McpHeaderRedactor.redactUrl(stored)
        assertEquals(stored, effectiveUpdateUrl(masked, stored))
        assertEquals("a new URL is taken as given", "https://other.example.com/mcp", effectiveUpdateUrl("https://other.example.com/mcp", stored))
        assertEquals(stored, effectiveUpdateUrl(stored, stored))
    }
}

package me.rerere.rikkahub.data.ai.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Ten-lens 03-P2 - MCP tool results are bounded before they reach a prompt or a decode. */
class McpResultBoundsTest {

    @Test
    fun `text under the cap passes through untouched`() {
        assertEquals("hello", boundMcpText("hello"))
        val exact = "x".repeat(MAX_MCP_TEXT_CHARS)
        assertEquals(exact, boundMcpText(exact))
    }

    @Test
    fun `text over the cap is truncated with an omitted-chars marker`() {
        val big = "x".repeat(MAX_MCP_TEXT_CHARS + 123)
        val bounded = boundMcpText(big)
        assertTrue(bounded.startsWith("x".repeat(MAX_MCP_TEXT_CHARS)))
        assertTrue(bounded.contains("123 chars omitted"))
        assertTrue(bounded.length < big.length + 64)
    }

    @Test
    fun `oversized base64 is refused before decode`() {
        assertFalse(mcpImageOversized(1024))
        // ~24M base64 chars decode to ~18 MB - over the 8 MB cap.
        assertTrue(mcpImageOversized(24_000_000))
        assertTrue(mcpImageOversized(MAX_MCP_IMAGE_BYTES / 3 * 4 + 8))
    }

    @Test
    fun `callTool routes text parts through the bound and pre-checks images`() {
        val src = File("src/main/java/me/rerere/rikkahub/data/ai/mcp/McpManager.kt").readText().replace("\r\n", "\n")
        assertTrue(src.contains("UIMessagePart.Text(boundMcpText(content.text))"))
        assertTrue(src.contains("mcpImageOversized(image.data.length)"))
    }
}

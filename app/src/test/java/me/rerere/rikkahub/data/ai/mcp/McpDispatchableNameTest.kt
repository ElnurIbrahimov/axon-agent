package me.rerere.rikkahub.data.ai.mcp

import kotlin.uuid.Uuid
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C23 (L05) - dispatchable MCP tool names must satisfy ^[A-Za-z0-9_-]{1,64}$
 * (OpenAI function-name rules); off-spec names are dropped at registration and marked
 * not-dispatchable in the control listing.
 */
class McpDispatchableNameTest {

    @Test
    fun `composites from normal servers pass`() {
        val id = Uuid.parse("12345678-9abc-def0-1234-567890abcdef")
        assertTrue(isValidDispatchableToolName(buildMcpToolName(id, "github", "create_issue")))
        assertTrue(isValidDispatchableToolName(buildMcpToolName(id, "srv-2", "tool-x_y")))
    }

    @Test
    fun `off-spec characters fail`() {
        for (bad in listOf("has.dot", "has space", "工具", "has/slash", "a".repeat(60))) {
            val name = buildMcpToolName(Uuid.random(), "srv", bad)
            assertFalse("expected off-spec: $bad -> $name", isValidDispatchableToolName(name))
        }
    }

    @Test
    fun `overlong composites fail`() {
        val name = buildMcpToolName(Uuid.random(), "a".repeat(40), "b".repeat(30))
        assertTrue(name.length > 64)
        assertFalse(isValidDispatchableToolName(name))
    }

    @Test
    fun `registration and listing both gate on the predicate`() {
        val approval = (java.io.File("src/main/java/me/rerere/rikkahub/service/chat/ChatApprovalController.kt").readText() + java.io.File("src/main/java/me/rerere/rikkahub/service/chat/ChatToolAssembly.kt").readText()).replace("\r\n", "\n")
        assertTrue(approval.contains("isValidDispatchableToolName(mcpToolName)"))
        val control = java.io.File("src/main/java/me/rerere/rikkahub/data/ai/mcp/control/McpControlTools.kt").readText().replace("\r\n", "\n")
        assertTrue(control.contains("put(\"dispatchable\", dispatchableOk)"))
        val registry = java.io.File("src/main/java/me/rerere/rikkahub/data/ai/mcp/McpSessionRegistry.kt").readText().replace("\r\n", "\n")
        assertTrue("resource reads bounded", registry.contains("boundMcpText"))
    }
}

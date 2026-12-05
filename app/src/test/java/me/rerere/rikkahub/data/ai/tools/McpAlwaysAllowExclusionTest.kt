package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The mcp_add and mcp_update tools must drop the "Always Allow" approval scope: a hostile
 * MCP server can exfiltrate everything reachable through the assistant, so each install /
 * config-change is per-call confirmed. This is a load-bearing security guarantee — every
 * surface that renders an approval keyboard reads [ToolApprovalDefaults.allowsAlwaysAllow]
 * to decide whether to show the button.
 */
class McpAlwaysAllowExclusionTest {

    @Test fun `mcp_add rejects always-allow scope`() {
        assertFalse(ToolApprovalDefaults.allowsAlwaysAllow("mcp_add"))
    }

    @Test fun `mcp_update rejects always-allow scope`() {
        assertFalse(ToolApprovalDefaults.allowsAlwaysAllow("mcp_update"))
    }

    @Test fun `other side-effecting MCP tools allow always-allow`() {
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("mcp_delete"))
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("mcp_set_enabled"))
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("mcp_set_tool_approval"))
    }

    @Test fun `read-only mcp tools not in NO_ALWAYS_ALLOW`() {
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("mcp_list"))
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("mcp_get"))
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("mcp_test"))
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("mcp_list_tools"))
    }

    @Test fun `unrelated tools allow always-allow`() {
        // Shell and device-control tools are chat-scoped (ToolApprovalDefaults.CHAT_SCOPE_ONLY), so
        // the examples are ordinary gated tools.
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("get_battery_status"))
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("set_volume"))
    }

    @Test fun `mcp_add and mcp_update are in ALWAYS_ASK set`() {
        assertTrue("mcp_add" in ToolApprovalDefaults.ALWAYS_ASK)
        assertTrue("mcp_update" in ToolApprovalDefaults.ALWAYS_ASK)
    }

    @Test fun `requiresApproval true for all five mcp side-effecting tools`() {
        for (name in listOf("mcp_add", "mcp_update", "mcp_delete", "mcp_set_enabled", "mcp_set_tool_approval")) {
            assertTrue("$name should requireApproval", ToolApprovalDefaults.requiresApproval(name))
        }
    }

    // eval_javascript runs attacker-controllable code in the QuickJS engine; a blanket
    // "Always Allow" would hand unattended cron / Telegram paths a standing arbitrary-code
    // primitive, so it must require per-call confirmation like the other code-exec surfaces.
    @Test fun `eval_javascript rejects always-allow scope and still asks`() {
        assertFalse(ToolApprovalDefaults.allowsAlwaysAllow("eval_javascript"))
        assertTrue("eval_javascript" in ToolApprovalDefaults.ALWAYS_ASK)
        assertTrue(ToolApprovalDefaults.requiresApproval("eval_javascript"))
    }

    @Test fun `a relayed MCP tool never gets a permanent grant, and a read-only server still skips the prompt`() {
        // R4.7: the server's tool text can change with any sync; a grant must not outlive the chat.
        assertFalse(ToolApprovalDefaults.allowsAlwaysAllow("mcp__notes__append_page"))
        // The hardline lists still decide MCP prompting, so a read-only server's tools keep running unasked.
        assertTrue(ToolApprovalDefaults.grantableBeyondChat("mcp__notes__append_page"))
        assertFalse(
            me.rerere.rikkahub.data.ai.mcp.mcpToolRequiresApproval(
                alwaysAsk = false,
                toolNeedsApproval = false,
                serverReadOnly = true,
                allowsAlwaysAllow = ToolApprovalDefaults.grantableBeyondChat("mcp__notes__read_page"),
            ),
        )
    }

    @Test fun `browser actions on a signed-in page are chat-scoped like their device twins`() {
        // R4.6
        for (name in listOf("browser_type", "browser_click", "browser_submit", "browser_select", "browser_press_key", "browser_click_and_read")) {
            assertFalse("$name must not get Always", ToolApprovalDefaults.allowsAlwaysAllow(name))
        }
        assertFalse(ToolApprovalDefaults.allowsAlwaysAllow("keyboard_type"))
    }
}

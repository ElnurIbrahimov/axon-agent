package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The owner's rule: with YOLO on, nearly everything runs - web fetches, Telegram sends, SMS,
 * deletes, run_js, memory writes. Only the install tools (ASK_EVEN_IN_YOLO: MCP servers and
 * skills, which persist into every later chat) still ask every call. NO_ALWAYS_ALLOW keeps
 * its narrower meaning: no PERMANENT grant, so a stored always-allow never covers those tools,
 * while a chat grant does.
 *
 * Headless runs keep their approve-everything behaviour: they have no surface to ask on,
 * and the gates above decide whether the tool may run at all.
 */
class AutoApprovalDecisionTest {

    private fun decide(
        toolName: String,
        yolo: Boolean = false,
        headless: Boolean = false,
        chatGrant: Boolean = false,
        always: Boolean = false,
        workspace: Boolean = false,
    ) = shouldAutoApproveTool(toolName, yolo, headless, chatGrant, always, workspace)

    @Test
    fun `yolo does not approve installing an MCP server or a skill`() {
        for (tool in ToolApprovalDefaults.ASK_EVEN_IN_YOLO) {
            assertFalse("$tool must ask under YOLO", decide(tool, yolo = true))
            assertFalse("$tool must ask despite a chat grant", decide(tool, chatGrant = true))
        }
    }

    /**
     * Group E fix round 5, N14: who counts as the owner (the bot's token, Default chat, the whitelist)
     * decides who gets every tool and every Allow, so changing it asks every call, YOLO or not.
     */
    @Test
    fun `yolo does not approve changing who counts as him`() {
        for (tool in listOf("telegram_set_default_chat", "telegram_add_whitelist", "telegram_remove_whitelist", "telegram_set_token")) {
            assertFalse("$tool must ask under YOLO", decide(tool, yolo = true))
            assertFalse("$tool must ask despite a chat grant", decide(tool, chatGrant = true))
            assertFalse("$tool is never remembered", decide(tool, always = true))
        }
    }

    @Test
    fun `yolo approves the per-call-consent tools the owner chose to let run`() {
        for (tool in listOf("web_fetch", "telegram_send_message", "send_sms", "batch_delete", "run_js", "memory_tool", "open_url")) {
            assertTrue("$tool runs under YOLO", decide(tool, yolo = true))
        }
    }

    @Test
    fun `a chat grant covers a per-call-consent tool but a stored always grant does not`() {
        assertTrue(decide("web_fetch", chatGrant = true))
        assertFalse(decide("web_fetch", always = true))
    }

    @Test
    fun `every install tool is also never permanent`() {
        assertTrue(ToolApprovalDefaults.NO_ALWAYS_ALLOW.containsAll(ToolApprovalDefaults.ASK_EVEN_IN_YOLO))
    }

    @Test
    fun `yolo still approves an ordinary gated tool`() {
        assertTrue(decide("tap", yolo = true))
    }

    @Test
    fun `headless keeps approving an install tool`() {
        val forbidden = ToolApprovalDefaults.ASK_EVEN_IN_YOLO.first()
        assertTrue(decide(forbidden, headless = true))
    }

    @Test
    fun `ask_user is answered only where nobody can be asked`() {
        assertFalse(decide("ask_user", yolo = true, chatGrant = true, always = true))
        assertTrue(decide("ask_user", headless = true))
    }

    @Test
    fun `a shell tool runs on a chat grant but never on a permanent one`() {
        // One permanent tap on a shell tool let any later prompt injection run commands silently.
        // Shell grants last for the chat they were given in.
        for (shell in listOf("termux_run_command", "termux_session_send", "shizuku_exec", "ssh_exec")) {
            assertFalse("$shell must not run on Always", decide(shell, always = true))
            assertTrue("$shell runs on a chat grant", decide(shell, chatGrant = true))
            assertFalse("$shell offers no Always button", ToolApprovalDefaults.allowsAlwaysAllow(shell))
        }
    }

    @Test
    fun `an Always tap on a shell tool becomes a chat grant`() {
        assertEquals(
            me.rerere.rikkahub.service.ChatService.ApprovalScope.ChatScope,
            me.rerere.rikkahub.service.chat.effectiveGrantScope(
                "termux_run_command",
                me.rerere.rikkahub.service.ChatService.ApprovalScope.Always,
            ),
        )
        assertEquals(
            me.rerere.rikkahub.service.ChatService.ApprovalScope.Always,
            me.rerere.rikkahub.service.chat.effectiveGrantScope(
                "set_volume",
                me.rerere.rikkahub.service.ChatService.ApprovalScope.Always,
            ),
        )
    }

    @Test
    fun `an Always on a tool with no permanent grant is recorded as a chat grant`() {
        val always = me.rerere.rikkahub.service.ChatService.ApprovalScope.Always
        for (name in listOf("web_fetch", "run_js", "mcp__s__t")) {
            assertEquals(
                name,
                me.rerere.rikkahub.service.ChatService.ApprovalScope.ChatScope,
                me.rerere.rikkahub.service.chat.effectiveGrantScope(name, always),
            )
        }
        for (name in listOf("set_volume", "workspace_write_file")) {
            assertEquals(name, always, me.rerere.rikkahub.service.chat.effectiveGrantScope(name, always))
        }
    }

    @Test
    fun `an always-allow grant does not cover a workspace tool`() {
        assertFalse(decide("workspace_write_file", always = true, workspace = true))
        assertTrue(decide("workspace_write_file", always = true, workspace = false))
    }

    @Test
    fun `a chat-scope grant does not cover a workspace tool`() {
        // audit-2026-10-23 1.4 - a workspace tool's needsApproval is argument-derived (the path,
        // via pathOutsideWritableRoots), so a name-scoped "Allow for this chat" earned by one
        // in-roots write must not stand in for the next write's path decision. Same shape as the
        // always-allow exclusion above; before this, the chat grant skipped it.
        assertFalse(decide("workspace_write_file", chatGrant = true, workspace = true))
        assertTrue(decide("workspace_write_file", chatGrant = true, workspace = false))
    }
}

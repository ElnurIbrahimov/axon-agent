package me.rerere.rikkahub.service.chat

import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * C1: a per-host task grant is his, for a task he is in. It never applies in someone else's turn,
 * in an unattended run (cron, workflow, sub-agent, RUN_TASK: HeadlessConversations.mark) or a turn
 * the app wrote, and it ends with the task like the shell grants do. Fix round 2: it remembers the
 * call that made it, and once paused it stays paused until he grants again.
 */
class HostGrantPresenceTest {

    private fun live(chat: Uuid, othersTurn: Boolean = false, host: String = "api.example.com") =
        hostGrantLive(chat, othersTurn, host)

    @Test
    fun `a host grant applies only in a task he is in`() {
        val chat = Uuid.random()
        assertNull("none yet", live(chat))
        ToolApprovalAllowList.grantHostForTask(chat, "api.example.com", origin = "o1")
        try {
            assertEquals(ToolApprovalAllowList.HostGrant(origin = "o1", paused = false), live(chat))
            assertNull("another host", live(chat, host = "evil.example"))
            assertNull("someone else's turn", live(chat, othersTurn = true))
            HeadlessConversations.beginAppTurn(chat)
            assertNull("a turn the app wrote", live(chat))
            HeadlessConversations.endAppTurn(chat)
            HeadlessConversations.mark(chat)
            assertNull("an unattended run", live(chat))
            HeadlessConversations.unmark(chat)
            assertTrue(live(chat) != null)
            ToolApprovalAllowList.endTurn(chat)
            assertNull("it ends with the task", live(chat))
        } finally {
            HeadlessConversations.unmark(chat)
            ToolApprovalAllowList.clearChat(chat)
        }
    }

    @Test
    fun `fix round 2, a paused grant stays paused until he grants again`() {
        val chat = Uuid.random()
        try {
            ToolApprovalAllowList.grantHostForTask(chat, "api.example.com", origin = "o1")
            ToolApprovalAllowList.pauseHostGrant(chat, "api.example.com")
            assertEquals(ToolApprovalAllowList.HostGrant(origin = "o1", paused = true), live(chat))
            assertEquals("still paused later", true, live(chat)?.paused)
            ToolApprovalAllowList.grantHostForTask(chat, "api.example.com", origin = "o2")
            assertEquals(ToolApprovalAllowList.HostGrant(origin = "o2", paused = false), live(chat))
        } finally {
            ToolApprovalAllowList.clearChat(chat)
        }
    }

    @Test
    fun `his task grant on a read of one host grants that host, from that call, not the tool`() {
        val chat = Uuid.random()
        fun call(command: String) = me.rerere.ai.ui.UIMessagePart.Tool(
            toolCallId = "c1",
            toolName = "termux_run_command",
            input = kotlinx.serialization.json.buildJsonObject { put("command", kotlinx.serialization.json.JsonPrimitive(command)) }.toString(),
        )
        try {
            recordChatScopeGrant(chat, call("curl -s https://api.example.com/v1"))
            assertEquals(ToolApprovalAllowList.HostGrant(origin = "c1", paused = false), ToolApprovalAllowList.hostGrant(chat, "api.example.com"))
            assertFalse("the tool itself stays asking", ToolApprovalAllowList.isAllowedForChat(chat, "termux_run_command"))
            recordChatScopeGrant(chat, call("ls ~/proj"))
            assertTrue("an unflagged command keeps the tool's task grant", ToolApprovalAllowList.isAllowedForChat(chat, "termux_run_command"))
        } finally {
            ToolApprovalAllowList.clearChat(chat)
        }
    }

    @Test
    fun `a host grant runs out after the shell grants' idle time`() {
        val chat = Uuid.random()
        val clock = ToolApprovalAllowList.clock
        var now = 1_000L
        ToolApprovalAllowList.clock = { now }
        try {
            ToolApprovalAllowList.grantHostForTask(chat, "api.example.com", origin = "o1")
            assertTrue(ToolApprovalAllowList.hasLiveShellGrant(chat))
            now += ToolApprovalAllowList.SHELL_GRANT_IDLE_MS
            assertNull(live(chat))
        } finally {
            ToolApprovalAllowList.clock = clock
            ToolApprovalAllowList.clearChat(chat)
        }
    }
}

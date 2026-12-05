package me.rerere.rikkahub.service.chat

import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Wave 1, B1 ruling: in a turn he is not present for (the standup, Termux Continue, a sub-agent's
 * report: a turn the app wrote), every Termux shell and ssh call parks with a card, past YOLO and
 * every grant, and Shizuku is refused not_present. His own turns and unattended runs keep their rules.
 */
class ShellParksWhenAwayTest {

    private val shells = listOf(
        "termux_run_command", "termux_session_start", "termux_session_send", "ssh_exec", "ssh_exec_saved",
        // Wave 3: the rest of the Termux, ssh and job tools that act or read a live session.
        "ssh_upload", "ssh_download", "termux_session_read", "exec_job_stop", "termux_write_file", "termux_edit_file",
        "termux_session_kill", "ssh_forget_host_key", "skill_export_to_termux", "skill_import_from_termux",
    )

    @Test
    fun `in a turn the app wrote every Termux shell and ssh call parks, Shizuku is refused`() {
        val chat = Uuid.random()
        HeadlessConversations.beginAppTurn(chat)
        try {
            shells.forEach { assertTrue(it, shellParksWhenAway(chat, it)) }
            listOf("web_fetch", "termux_session_list", "exec_jobs_list").forEach { assertFalse(it, shellParksWhenAway(chat, it)) }
            assertTrue(personalReadRefused(chat, "shizuku_exec", """{"command":"id"}"""))
            assertFalse("a Termux shell is parked, not refused", personalReadRefused(chat, "termux_run_command", """{"command":"ls"}"""))
        } finally {
            HeadlessConversations.endAppTurn(chat)
        }
    }

    @Test
    fun `in his own turn nothing parks, and an unattended run keeps its own rules`() {
        val chat = Uuid.random()
        shells.forEach { assertFalse(it, shellParksWhenAway(chat, it)) }
        assertFalse(personalReadRefused(chat, "shizuku_exec", """{"command":"id"}"""))
        HeadlessConversations.mark(chat)
        try {
            // A job's run has no one to tap a card: its unattended tier refuses or runs a granted call.
            shells.forEach { assertFalse(it, shellParksWhenAway(chat, it)) }
        } finally {
            HeadlessConversations.unmark(chat)
        }
    }

    @Test
    fun `a parked call waits even where YOLO or a grant would approve it, after the floor`() = kotlinx.coroutines.runBlocking {
        val auto = me.rerere.ai.ui.ToolApprovalState.Auto
        val parked = me.rerere.rikkahub.data.ai.decideApprovalState(
            approvalState = auto, hardlineReason = null, headlessBlocked = false, needsApproval = false,
            isAutoApproved = { true }, parksWhenAway = true,
        )
        org.junit.Assert.assertEquals(me.rerere.ai.ui.ToolApprovalState.Pending, parked)
        val floor = me.rerere.rikkahub.data.ai.decideApprovalState(
            approvalState = auto, hardlineReason = "rm -rf /", headlessBlocked = false, needsApproval = true,
            isAutoApproved = { true }, parksWhenAway = true,
        )
        assertTrue(floor is me.rerere.ai.ui.ToolApprovalState.Denied)
        val approved = me.rerere.ai.ui.ToolApprovalState.Approved
        org.junit.Assert.assertEquals(
            "his tap on the parked card runs it",
            approved,
            me.rerere.rikkahub.data.ai.decideApprovalState(
                approvalState = approved, hardlineReason = null, headlessBlocked = false, needsApproval = true,
                isAutoApproved = { false }, parksWhenAway = true,
            ),
        )
    }

    @Test
    fun `a tool of an MCP server on his network is refused when he is away, like web_fetch to his servers`() {
        val chat = Uuid.random()
        val lan = setOf("mcp__nas__")
        assertFalse(lanMcpRefused(chat, "mcp__nas__list_files", lan))
        HeadlessConversations.beginAppTurn(chat)
        try {
            assertTrue(lanMcpRefused(chat, "mcp__nas__list_files", lan))
            assertFalse("a public server's tool", lanMcpRefused(chat, "mcp__github__search", lan))
        } finally {
            HeadlessConversations.endAppTurn(chat)
        }
    }
}

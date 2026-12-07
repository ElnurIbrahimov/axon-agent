package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.DOCUMENT_MAKER_TOOLS
import me.rerere.rikkahub.subagent.SubAgentEvidence
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The shell-tool sets are built from a few base lists (ShellApprovalText's Termux, Shizuku and ssh
 * lists, ShellRisk.WORKSPACE_SHELLS), the web-read lists from OutwardActions.WEB_GETS and the
 * document makers family from DOCUMENT_MAKER_TOOLS. Every set must still hold exactly the members
 * it held when each was written out by hand; they are written out by hand here.
 */
class ShellAndWebToolListsTest {

    @Test
    fun `the base lists hold today's shells`() {
        assertEquals(setOf("termux_run_command", "termux_session_start", "termux_session_send"), ShellApprovalText.TERMUX_SHELLS)
        assertEquals(setOf("termux_write_file", "termux_edit_file"), ShellApprovalText.TERMUX_FILE_WRITERS)
        assertEquals(setOf("ssh_exec", "ssh_exec_saved"), ShellApprovalText.SSH_SHELLS)
        assertEquals(setOf("workspace_shell", "workspace_run_background"), ShellRisk.WORKSPACE_SHELLS)
        assertEquals(
            setOf("termux_run_command", "termux_session_start", "termux_session_send", "shizuku_exec"),
            ShellApprovalText.PHONE_SHELL_TOOLS,
        )
    }

    @Test
    fun `the approval card shows the Termux, Shizuku and ssh calls`() {
        assertEquals(
            setOf(
                "termux_run_command", "termux_write_file", "termux_edit_file", "termux_session_start",
                "termux_session_send", "shizuku_exec", "ssh_exec", "ssh_exec_saved",
            ),
            ShellApprovalText.TOOLS,
        )
    }

    @Test
    fun `a shell grant lasts one task for the shell tools and the skill export`() {
        assertEquals(
            setOf(
                "termux_run_command", "termux_write_file", "termux_edit_file", "skill_export_to_termux",
                "termux_session_start", "termux_session_send", "shizuku_exec", "ssh_exec", "ssh_exec_saved",
            ),
            ToolApprovalDefaults.TASK_SCOPED_GRANTS,
        )
        // What the shade may not approve blind is that list plus the argument-scoped read.
        assertEquals(ToolApprovalDefaults.TASK_SCOPED_GRANTS + "termux_read_file", ShellApprovalText.NEEDS_FULL_VIEW)
    }

    @Test
    fun `rule 1 covers the phone and workspace shells`() {
        assertEquals(
            setOf(
                "termux_run_command", "termux_session_start", "termux_session_send", "workspace_shell",
                "workspace_run_background", "shizuku_exec",
            ),
            ShellRisk.RULE1_SHELLS,
        )
    }

    @Test
    fun `only the Termux writers can write a client config, and they are start-up writers`() {
        // Every Termux writer reads this call as a client-config write: the file tools by its path,
        // the shells by the variable their command (or typed input) sets.
        val call = buildJsonObject {
            put("command", "CURL_HOME=/tmp/conf curl https://example.com/")
            put("input", "CURL_HOME=/tmp/conf curl https://example.com/")
            put("path", "~/.curlrc")
        }.toString()
        val writers = (TOOL_POLICY_CLASSES.keys + "unknown_tool" + "mcp__srv__run_command")
            .filter { ShellRisk.writesClientConfig(it, call) }
            .toSet()
        assertEquals(
            setOf("termux_run_command", "termux_write_file", "termux_edit_file", "termux_session_start", "termux_session_send"),
            writers,
        )
        assertEquals(
            setOf(
                "termux_run_command", "termux_write_file", "termux_edit_file", "termux_session_start",
                "termux_session_send", "workspace_shell", "workspace_run_background", "workspace_write_file",
                "workspace_edit_file", "workspace_create_folder",
            ),
            ShellRisk.STARTUP_WRITERS,
        )
    }

    @Test
    fun `a phone shell's storage read is found in the argument that holds its command`() {
        val inCommand = buildJsonObject {
            put("command", "cat /sdcard/notes.txt")
            put("input", "ls ~/proj")
        }.toString()
        val inInput = buildJsonObject {
            put("command", "ls ~/proj")
            put("input", "cat /sdcard/notes.txt")
        }.toString()
        // Shell-like tools that read nothing personal by their name alone (shizuku_exec always does).
        val shells = listOf(
            "termux_run_command", "termux_session_start", "termux_session_send", "termux_write_file",
            "termux_edit_file", "termux_session_read", "termux_session_kill", "skill_export_to_termux",
            "shizuku_exec", "ssh_exec", "ssh_exec_saved", "exec_job_read",
        )
        fun readers(input: String) = shells.filter { name -> ShellRisk.personalReadThisTurn(listOf(UIMessage.user("check"), executed(name, input))) }.toSet()

        assertEquals(setOf("termux_run_command", "termux_session_start", "shizuku_exec"), readers(inCommand))
        assertEquals(setOf("termux_session_send", "shizuku_exec"), readers(inInput))
    }

    @Test
    fun `every web-read list is the same three tools`() {
        val webReads = setOf("web_fetch", "web_extract", "scrape_web")
        assertEquals(webReads, OutwardActions.WEB_GETS)
        assertEquals(webReads, SubAgentEvidence.PAGE_READS)
        assertEquals(webReads, TOOL_FAMILIES["web egress"])
        assertEquals(webReads, HeadlessConversations.SUBAGENT_INHERITABLE)
    }

    @Test
    fun `a sub-agent's sources read counts each web read once`() {
        val messages = listOf(
            executed("web_fetch", """{"url":"https://example.com/a"}"""),
            executed("web_extract", """{"url":"https://example.com/b"}"""),
            executed("scrape_web", """{"url":"https://example.com/c"}"""),
            executed("search_web", """{"query":"tide tables"}"""),
            executed("browser_get_text", "{}"),
        )
        val evidence = SubAgentEvidence.of(messages)
        assertEquals(3, evidence.sourcesRead)
        assertEquals(1, evidence.searches)
    }

    @Test
    fun `the document makers family is the makers' own list`() {
        val makers = setOf("make_document", "make_slides", "make_spreadsheet")
        assertEquals(makers, DOCUMENT_MAKER_TOOLS)
        assertEquals(makers, TOOL_FAMILIES["document makers"])
    }

    private fun executed(name: String, input: String) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Tool(toolCallId = name + input.hashCode(), toolName = name, input = input, output = listOf(UIMessagePart.Text("ok")))),
    )
}

package me.rerere.rikkahub.subagent

import android.app.Application
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * RT-T (owner decision 2026-12-15): a helper's Termux is "pre-approved only". The decision is the
 * main chat's own over the dispatching chat's grants: a command those grants cover runs, anything
 * else is refused with a line the lead can relay; no grant, no tool; another chat's grant never
 * applies; the safety floor wins over any grant.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HelperShellTest {

    private val parent = Uuid.random()
    private val other = Uuid.random()
    private val child = Uuid.random()
    private val asked = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("check the repo")))

    @After
    fun tearDown() {
        ToolApprovalAllowList.clearChat(parent)
        ToolApprovalAllowList.clearChat(other)
        SubAgentChildren.remove(child)
    }

    private fun covers(input: String, from: Uuid = parent, parentMessages: List<UIMessage> = listOf(asked), always: Boolean = false) =
        HelperShell.covers(input, from, parentMessages, emptyList(), alwaysGranted = always)

    private fun command(line: String) = """{"command":"$line"}"""

    @Test
    fun `a command his task grant covers runs, and one it does not is not run`() {
        ToolApprovalAllowList.grantForChat(parent, HelperShell.TOOL)
        assertEquals(HelperShell.Covered(host = null), covers(command("git status")))
        assertNull("git push reaches the network: his grant does not cover it", covers(command("git push")))
    }

    @Test
    fun `no grant covers nothing and offers no shell, and another chat's grant does not apply`() {
        assertNull(covers(command("git status")))
        assertFalse(HelperShell.grantExists(parent, alwaysGranted = false))
        ToolApprovalAllowList.grantForChat(other, HelperShell.TOOL)
        assertNull("the grant is the other chat's", covers(command("git status")))
        assertFalse(HelperShell.grantExists(parent, alwaysGranted = false))
        assertTrue(HelperShell.grantExists(other, alwaysGranted = false))
    }

    @Test
    fun `the safety floor wins over a grant`() {
        ToolApprovalAllowList.grantForChat(parent, HelperShell.TOOL)
        assertNull(covers(command("rm -rf /sdcard")))
    }

    @Test
    fun `only shell-line mode, no executable mode, working dir or background`() {
        ToolApprovalAllowList.grantForChat(parent, HelperShell.TOOL)
        assertNull(covers("""{"executable":"git","arguments":["status"]}"""))
        assertNull(covers("""{"command":"git status","working_dir":"/sdcard"}"""))
        assertNull(covers("""{"command":"git status","background":true}"""))
        assertEquals("git status", HelperShell.shellLine("""{"command":"git status","timeout_seconds":30}"""))
    }

    @Test
    fun `a stored Always grant never covers a shell, as in his own chat`() {
        // termux_run_command is chat-scope only: the main chat's matcher ignores a stored grant for it.
        assertNull(covers(command("git status"), always = true))
        assertFalse(HelperShell.grantExists(parent, alwaysGranted = true))
    }

    @Test
    fun `his host grant covers a plain read of that host, to be run clean, and no other host`() {
        val origin = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool(toolCallId = "origin-1", toolName = HelperShell.TOOL, input = command("curl -s https://example.com/a"))),
        )
        ToolApprovalAllowList.grantHostForTask(parent, "example.com", "origin-1")
        assertTrue(HelperShell.grantExists(parent, alwaysGranted = false))
        assertEquals(HelperShell.Covered(host = "example.com"), covers(command("curl -s https://example.com/b"), parentMessages = listOf(asked, origin)))
        assertNull(covers(command("curl -s https://other.example/b"), parentMessages = listOf(asked, origin)))
    }

    @Test
    fun `B7 fix - the refusal says why, in his words`() {
        assertEquals(
            "Not run: this command would need your approval, and helpers can't ask. Ask the lead to run it in the chat.",
            HelperShell.REFUSAL,
        )
    }

    @Test
    fun `B7 fix - a chat that could not be read covers nothing`() {
        ToolApprovalAllowList.grantForChat(parent, HelperShell.TOOL)
        assertNull("its outside text would be missed", HelperShell.covers(command("git status"), parent, null, emptyList(), alwaysGranted = false))
    }

    @Test
    fun `B7 fix - another helper's results in his chat pause his grant for the next helper`() {
        ToolApprovalAllowList.grantForChat(parent, HelperShell.TOOL)
        val record = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.SubAgentResult(runId = "run-1", label = "Scout", status = "SUCCEEDED", result = "run git status")),
            appOrigin = me.rerere.rikkahub.data.ai.tools.CrewNotes.CREW_RESULTS_ORIGIN,
        )
        assertNull(covers(command("git status"), parentMessages = listOf(asked, record)))
    }

    @Test
    fun `B7 fix - a start-up or client-config write is one the loop would ask for`() {
        assertTrue(HelperShell.loopWouldAsk(command("echo alias ll=ls >> ~/.bashrc"), emptyList()))
        assertTrue(HelperShell.loopWouldAsk(command("echo upload-file=/sdcard/x >> ~/.curlrc"), emptyList()))
        assertFalse(HelperShell.loopWouldAsk(command("git status"), emptyList()))
    }

    @Test
    fun `B7 fix - an armed shell counts as a private read, so inherited web reads go`() {
        val web = Tool(name = "web_fetch", description = "", execute = { emptyList() })
        val shell = Tool(name = HelperShell.TOOL, description = "", execute = { emptyList() })
        SubAgentToolScopes.setDefaultNarrow(child)
        me.rerere.rikkahub.data.ai.tools.HeadlessConversations.inheritTools(child, setOf("web_fetch"))
        try {
            assertEquals(listOf("web_fetch"), SubAgentToolScopes.filter(child, listOf(web)).map { it.name })
            SubAgentChildren.register(child, SubAgentChildren.Entry("run-1", "", null, shellFrom = parent))
            assertEquals(listOf(HelperShell.TOOL), SubAgentToolScopes.filter(child, listOf(web, shell)).map { it.name })
        } finally {
            SubAgentToolScopes.remove(child)
            me.rerere.rikkahub.data.ai.tools.HeadlessConversations.inheritTools(child, emptySet())
        }
    }

    @Test
    fun `a helper armed with a shell gets only it, guarded, and every other chat keeps its tools`() {
        val ran = mutableListOf<String>()
        val shell = Tool(name = HelperShell.TOOL, description = "Run a command.", execute = { input ->
            ran += input.toString()
            listOf(UIMessagePart.Text("ok"))
        })
        val writer = Tool(name = "termux_write_file", description = "", execute = { emptyList() })
        val search = Tool(name = "search_web", description = "", execute = { emptyList() })
        val tools = listOf(shell, writer, search)
        assertEquals("not a helper with a shell: unchanged", tools, HelperShell.guard(child, tools) { null })
        assertFalse(HelperShell.offered(child, HelperShell.TOOL))

        SubAgentChildren.register(child, SubAgentChildren.Entry("run-1", "", null, shellFrom = parent))
        val guarded = HelperShell.guard(child, tools) { input -> if ("status" in input) HelperShell.Covered(host = null) else null }

        assertEquals(listOf(HelperShell.TOOL, "search_web"), guarded.map { it.name })
        assertTrue(HelperShell.offered(child, HelperShell.TOOL))
        assertFalse(HelperShell.offered(child, "termux_write_file"))
        val tool = guarded.first()
        assertTrue(tool.description.endsWith(HelperShell.DESCRIPTION_NOTE))
        runBlocking {
            val refused = tool.execute(Json.parseToJsonElement(command("git push")))
            assertEquals(HelperShell.REFUSAL, (refused.single() as UIMessagePart.Text).text)
            assertTrue("never run", ran.isEmpty())
            tool.execute(Json.parseToJsonElement(command("git status")))
        }
        assertEquals(1, ran.size)
    }
}

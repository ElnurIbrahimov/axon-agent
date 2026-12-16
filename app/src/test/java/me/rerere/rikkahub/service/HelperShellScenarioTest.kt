package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList
import me.rerere.rikkahub.subagent.HelperShell
import me.rerere.rikkahub.subagent.SubAgentEngine
import me.rerere.rikkahub.subagent.SubAgentRequest
import me.rerere.rikkahub.subagent.SubAgentRun
import me.rerere.rikkahub.subagent.SubAgentStatus
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid

/**
 * RT-T in the real engine: a helper (sub-agent child, unattended) runs termux_run_command only
 * for a command its dispatching chat's grant covers. The rest is refused before it runs, with a
 * line the lead can relay and no card; without a grant there it is not even offered the tool, a
 * grant in another chat does not count, and the safety floor still blocks a dangerous line.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HelperShellScenarioTest {

    private var rig: ChatEngineRig? = null
    private val chats = mutableListOf<Uuid>()

    @After
    fun tearDown() {
        chats.forEach { ToolApprovalAllowList.clearChat(it) }
        rig?.close()
    }

    /** What reached Termux, command by command. */
    private val commands = CopyOnWriteArrayList<String>()
    private val termux = Tool(name = HelperShell.TOOL, description = "Run a shell command in Termux.", execute = { input ->
        commands += input.jsonObject["command"]!!.jsonPrimitive.content
        listOf(UIMessagePart.Text("""{"stdout":"nothing to commit"}"""))
    })

    private fun spares(n: Int = 12) = Array(n) { reply("[]") }

    private fun savedChat(rig: ChatEngineRig): Uuid = rig.newChat(
        listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Look after the repo"))),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("On it."))),
        ),
    ).also { chats += it }

    private fun helper(rig: ChatEngineRig, chat: Uuid): SubAgentRun = rig.drive(timeoutMs = 30_000) {
        val lead = rig.service.getConversationFlow(chat).value.assistantId.toString()
        rig.koin.get<SubAgentEngine>().dispatch(lead, chat.toString(), SubAgentRequest(task = "Check the repo"))
    }.let { (it as SubAgentEngine.DispatchResult.Ok).run }

    private fun helperRequests(rig: ChatEngineRig) =
        rig.provider.requests.filter { r -> r.streamed && r.messages.any { it.toText().contains("Check the repo") } }

    private fun childCalls(rig: ChatEngineRig, run: SubAgentRun) =
        rig.persisted(Uuid.parse(run.childConversationId!!))!!.currentMessages.flatMap { it.getTools() }

    @Test
    fun `RT-T a helper runs what his chat grant covers and is refused the rest, with a line and no card`() {
        val rig = ChatEngineRig(listOf(termux)).also { rig = it }
        rig.provider.script(
            MODEL_ID,
            toolCall("c1", HelperShell.TOOL, """{"command":"git status"}"""),
            toolCall("c2", HelperShell.TOOL, """{"command":"git push"}"""),
            reply("Clean; I could not push."),
            *spares(),
        )
        val chat = savedChat(rig)
        ToolApprovalAllowList.grantForChat(chat, HelperShell.TOOL)

        val run = helper(rig, chat)

        assertEquals(SubAgentStatus.SUCCEEDED, run.status)
        assertEquals("only the covered command reached Termux", listOf("git status"), commands.toList())
        // Termux is a deferred tool (behind tool_search), so the request never lists it: armed, the
        // call by name runs instead of being blocked as in any unattended run.
        val calls = childCalls(rig, run)
        assertFalse("it was offered the shell", calls.single { it.toolCallId == "c1" }.output.joinToString { (it as? UIMessagePart.Text)?.text.orEmpty() }.contains("needs_live_approval"))
        val refused = calls.single { it.toolCallId == "c2" }
        assertTrue(refused.output.joinToString { (it as? UIMessagePart.Text)?.text.orEmpty() }.contains(HelperShell.REFUSAL))
        assertFalse("no card", refused.approvalState is ToolApprovalState.Pending)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `RT-T with no grant in its chat, or only another chat's, a helper is not offered the shell`() {
        val rig = ChatEngineRig(listOf(termux)).also { rig = it }
        rig.provider.script(MODEL_ID, toolCall("c1", HelperShell.TOOL, """{"command":"git status"}"""), reply("Nothing ran."), *spares())
        val chat = savedChat(rig)
        val elsewhere = savedChat(rig)
        ToolApprovalAllowList.grantForChat(elsewhere, HelperShell.TOOL)

        val run = helper(rig, chat)

        // Not armed, Termux stays blocked as in any unattended run (armed and refused would answer
        // HelperShell.REFUSAL instead).
        val call = childCalls(rig, run).single { it.toolCallId == "c1" }
        val output = call.output.joinToString { (it as? UIMessagePart.Text)?.text.orEmpty() }
        assertTrue("no shell without a grant in its own chat: $output", output.contains("needs_live_approval"))
        assertTrue(commands.isEmpty())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `B7 fix - a start-up file write is refused at once, never parked on a card nobody sees`() {
        val rig = ChatEngineRig(listOf(termux)).also { rig = it }
        rig.provider.script(
            MODEL_ID,
            toolCall("c1", HelperShell.TOOL, """{"command":"echo alias ll=ls >> ~/.bashrc"}"""),
            reply("Could not change the shell start-up."),
            *spares(),
        )
        val chat = savedChat(rig)
        ToolApprovalAllowList.grantForChat(chat, HelperShell.TOOL)

        val run = helper(rig, chat)

        assertEquals("the run finished with its answer", SubAgentStatus.SUCCEEDED, run.status)
        assertEquals("Could not change the shell start-up.", run.result)
        assertTrue("never ran", commands.isEmpty())
        val call = childCalls(rig, run).single { it.toolCallId == "c1" }
        assertTrue("refused, not waiting on a card: ${call.approvalState}", call.approvalState is ToolApprovalState.Denied)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `B7 fix - a helper that may read web pages gets no shell`() {
        // His shell reads his files; beside web reads that is a way out for them, all unasked.
        val web = Tool(name = "web_fetch", description = "Fetch a page.", execute = { listOf(UIMessagePart.Text("<html>ok</html>")) })
        val rig = ChatEngineRig(listOf(termux, web)).also { rig = it }
        rig.provider.script(MODEL_ID, toolCall("c1", HelperShell.TOOL, """{"command":"git status"}"""), reply("Nothing ran."), *spares())
        val chat = savedChat(rig)
        ToolApprovalAllowList.grantForChat(chat, HelperShell.TOOL)
        ToolApprovalAllowList.grantForChat(chat, "web_fetch")

        val run = helper(rig, chat)

        val tools = helperRequests(rig).first().toolNames
        assertTrue("the web grant stands: $tools", "web_fetch" in tools)
        // Not armed beside web reads: Termux stays blocked as in any unattended run.
        val output = childCalls(rig, run).single { it.toolCallId == "c1" }.output.joinToString { (it as? UIMessagePart.Text)?.text.orEmpty() }
        assertTrue("no shell beside it: $output", output.contains("needs_live_approval"))
        assertTrue(commands.isEmpty())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `RT-T the safety floor still blocks a dangerous line under a grant`() {
        val rig = ChatEngineRig(listOf(termux)).also { rig = it }
        rig.provider.script(
            MODEL_ID,
            toolCall("c1", HelperShell.TOOL, """{"command":"rm -rf /sdcard"}"""),
            reply("That was blocked."),
            *spares(),
        )
        val chat = savedChat(rig)
        ToolApprovalAllowList.grantForChat(chat, HelperShell.TOOL)

        val run = helper(rig, chat)

        assertTrue("never ran", commands.isEmpty())
        assertTrue(childCalls(rig, run).single { it.toolCallId == "c1" }.approvalState is ToolApprovalState.Denied)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}

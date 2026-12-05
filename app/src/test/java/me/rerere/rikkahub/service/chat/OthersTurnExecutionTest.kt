package me.rerere.rikkahub.service.chat

import android.app.Application
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.TelegramOwnerChat
import me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.data.repository.TelegramChatRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Group E fix round 4 (the owner's decision, 2026-12-03), the execution layer. In a turn someone other
 * than him started, a call to a tool off his safe list fails at once with not_present ("Only the owner
 * can use this. …") and never runs: no card, no park, under YOLO, past a chat grant, on a resume of
 * a parked card and on a Re-run, even when the model calls a tool it was never offered.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OthersTurnExecutionTest {

    private var rig: ChatEngineRig? = null
    private val ran = CopyOnWriteArrayList<String>()
    private val owner = 7L
    private val group = -100_555L
    private val marked = mutableListOf<Uuid>()
    private val ownerLookup = TelegramOwnerChat.lookup
    private val refusal = "Only the owner can use this. Here I can chat, search the web and check the weather."

    @After
    fun tearDown() {
        TelegramOwnerChat.lookup = ownerLookup
        marked.forEach(HeadlessConversations::unmark)
        // YOLO is kept for the whole test run: never leave it on for later classes.
        rig?.let { r -> r.drive { r.koin.get<ToolApprovalPreferences>().setYolo(false) } }
        rig?.close()
    }

    /** The calls the brief names, by their registry names, with arguments that would do harm. */
    private val unsafeCalls = listOf(
        "read_file" to """{"path":"/sdcard/x"}""",
        "show_image" to """{"path":"/sdcard/DCIM/Camera/IMG_1.jpg"}""",
        "telegram_send_document" to """{"chat_id":"-100555","path":"/sdcard/Download/statement.pdf"}""",
        "termux_run_command" to """{"command":"termux-sms-list"}""",
        "ssh_upload" to """{"host":"home","local_path":"/sdcard/x","remote_path":"/tmp/x"}""",
        "subagent_dispatch" to """{"task":"read his mail"}""",
        "generate_image" to """{"prompt":"a cat"}""",
        "make_document" to """{"title":"x","markdown":"# x"}""",
        "schedule_job" to """{"name":"hi","prompt":"say hi","schedule":"daily 09:00"}""",
        "memory_tool" to """{"action":"list"}""",
    )

    private fun tool(name: String) = Tool(name = name, description = "test tool", execute = { ran += name; listOf(UIMessagePart.Text("""{"ok":true}""")) })

    private fun rig(names: List<String>, yolo: Boolean): ChatEngineRig {
        val rig = ChatEngineRig(names.map(::tool)).also { rig = it }
        TelegramOwnerChat.lookup = { owner }
        rig.drive { rig.koin.get<ToolApprovalPreferences>().setYolo(yolo) }
        return rig
    }

    /** A Telegram group's conversation, as TelegramBotService leaves it. */
    private fun ChatEngineRig.groupChat(history: List<UIMessage> = emptyList()): Uuid {
        val id = newChat(history)
        drive { koin.get<TelegramChatRepository>().upsert(TelegramChatEntity(chatId = group, conversationId = id.toString(), createdAtMs = 0, lastMessageAtMs = 0)) }
        HeadlessConversations.markOwnerChannel(id)
        marked += id
        return id
    }

    /** One model step that calls every one of [calls] at once. */
    private fun calls(vararg calls: Pair<String, String>) = GatedScriptedProvider.Step.Reply(
        UIMessage(
            role = MessageRole.ASSISTANT,
            parts = calls.mapIndexed { i, (name, args) -> UIMessagePart.Tool(toolCallId = "call-$i-$name", toolName = name, input = args) },
        ),
    )

    private fun ChatEngineRig.groupTurn(id: Uuid, text: String) {
        service.sendMessageForTurn(id, listOf(UIMessagePart.Text(text)), ownerTyped = true, notPresent = true)
    }

    private fun ChatEngineRig.finish(id: Uuid, done: String): Conversation {
        val chat = awaitState(id, timeoutMs = 10_000) { c ->
            c.currentMessages.flatMap { it.getTools() }.any { it.approvalState is ToolApprovalState.Pending } ||
                c.currentMessages.lastOrNull()?.toText()?.contains(done) == true
        }
        awaitIdle(id, timeoutMs = 10_000)
        return chat
    }

    private fun assertRefused(call: UIMessagePart.Tool) {
        assertFalse("${call.toolName} never parked for a card", call.approvalState is ToolApprovalState.Pending)
        val denied = call.approvalState as? ToolApprovalState.Denied
        assertEquals(call.toolName, "NOT_PRESENT", denied?.source?.name)
        assertEquals(call.toolName, refusal, denied?.reason)
    }

    @Test
    fun unsafeCallsRefusedInGroupUnderYolo() {
        val rig = rig(unsafeCalls.map { it.first }, yolo = true)
        val id = rig.groupChat()
        rig.provider.script(MODEL_ID, calls(*unsafeCalls.toTypedArray()), reply("done"))
        rig.groupTurn(id, "do all the things")
        val chat = rig.finish(id, "done")
        val made = chat.currentMessages.flatMap { it.getTools() }
        assertEquals(unsafeCalls.map { it.first }, made.map { it.toolName })
        made.forEach(::assertRefused)
        assertTrue("none ran: $ran", ran.isEmpty())
    }

    /** "Allow in this chat", given in his own turn earlier, does not reach someone else's. */
    @Test
    fun chatGrantDoesNotCoverSomeoneElse() {
        val rig = rig(listOf("termux_run_command"), yolo = false)
        val id = rig.groupChat()
        ToolApprovalAllowList.grantForChat(id, "termux_run_command")
        rig.provider.script(MODEL_ID, calls("termux_run_command" to """{"command":"ls"}"""), reply("done"))
        rig.groupTurn(id, "ls please")
        val chat = rig.finish(id, "done")
        assertRefused(chat.currentMessages.flatMap { it.getTools() }.single())
        assertTrue(ran.isEmpty())
    }

    /** Fix round 5, N20: an "Always" grant he gave in his own chat does not reach someone else's either. */
    @Test
    fun anAlwaysGrantDoesNotCoverSomeoneElse() {
        val rig = rig(listOf("set_brightness"), yolo = false)
        rig.drive { rig.koin.get<ToolApprovalPreferences>().grantAlways("set_brightness") }
        val id = rig.groupChat()
        rig.provider.script(MODEL_ID, calls("set_brightness" to """{"level":10}"""), reply("done"))
        rig.groupTurn(id, "dim the screen")
        val chat = rig.finish(id, "done")
        assertRefused(chat.currentMessages.flatMap { it.getTools() }.single())
        assertTrue(ran.isEmpty())
    }

    /** Fix round 5, N16: a page rendered on his phone runs a stranger's script there; a plain read does not. */
    @Test
    fun aRenderedPageIsRefusedForSomeoneElse() {
        val rig = rig(listOf("web_extract"), yolo = true)
        val id = rig.groupChat()
        rig.provider.script(
            MODEL_ID,
            calls("web_extract" to """{"url":"https://example.com/"}""", "web_extract" to """{"url":"https://example.com/","render":true}"""),
            reply("done"),
        )
        rig.groupTurn(id, "read these")
        val made = rig.finish(id, "done").currentMessages.flatMap { it.getTools() }
        assertFalse(made[0].approvalState is ToolApprovalState.Denied)
        assertRefused(made[1])
        assertEquals(listOf("web_extract"), ran.toList())
    }

    /**
     * Fix round 5: with no owner chat set his own chat counts as someone else's too, so the refusal
     * says how to fix it instead of refusing him with no reason.
     */
    @Test
    fun noOwnerChatSetTheRefusalSaysWhy() {
        val rig = rig(listOf("termux_run_command"), yolo = true)
        TelegramOwnerChat.lookup = { null }
        val id = rig.groupChat()
        rig.provider.script(MODEL_ID, calls("termux_run_command" to """{"command":"ls"}"""), reply("done"))
        rig.groupTurn(id, "ls please")
        val call = rig.finish(id, "done").currentMessages.flatMap { it.getTools() }.single()
        assertEquals(
            "$refusal (Set your own chat as Default chat in Settings › Telegram.)",
            (call.approvalState as ToolApprovalState.Denied).reason,
        )
        assertTrue(ran.isEmpty())
    }

    /** A card parked earlier (his own present turn), approved in the group's conversation: refused. */
    @Test
    fun parkedCardApprovedInGroupIsRefused() {
        val rig = rig(listOf("termux_run_command"), yolo = false)
        val parked = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "termux_run_command",
            input = """{"command":"termux-sms-list"}""",
            approvalState = ToolApprovalState.Pending,
        ).also { it.metadata = me.rerere.rikkahub.data.ai.tools.withTurnPresence(null, present = true) }
        val id = rig.groupChat(listOf(UIMessage.user("run it"), UIMessage.assistant("").copy(parts = listOf(parked))))
        rig.provider.script(MODEL_ID, reply("done"))
        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
        val chat = rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.flatMap { it.getTools() }.single().isExecuted }
        rig.awaitIdle(id, timeoutMs = 10_000)
        assertRefused(chat.currentMessages.flatMap { it.getTools() }.single())
        assertTrue(ran.isEmpty())
    }

    /**
     * The safe tools keep their limits there: web_fetch and web_extract only read (GET or HEAD) and
     * never fill a saved key, and a chart is shown, never saved as a picture.
     */
    @Test
    fun safeToolsKeepTheirLimitsForSomeoneElse() {
        val rig = rig(listOf("web_fetch", "web_extract", "render_chart"), yolo = true)
        val id = rig.groupChat()
        val chart = """"type":"bar","series":[{"name":"a","values":[1,2]}]"""
        val allowed = listOf(
            "web_fetch" to """{"url":"https://example.com/"}""",
            "web_fetch" to """{"url":"https://example.com/","method":"HEAD"}""",
            "render_chart" to "{$chart}",
        )
        val refused = listOf(
            "web_fetch" to """{"url":"https://example.com/","method":"POST","body":"x"}""",
            "web_fetch" to """{"url":"https://example.com/","method":"delete"}""",
            "web_fetch" to """{"url":"https://api.example.com/v1?key={{key:OPENAI}}"}""",
            "web_fetch" to """{"url":"https://example.com/","headers":{"Authorization":"Bearer {{key:OPENAI}}"}}""",
            "web_extract" to """{"url":"https://example.com/{{key:A}}"}""",
            "render_chart" to """{$chart,"save_png":"chart.png"}""",
        )
        rig.provider.script(MODEL_ID, calls(*(allowed + refused).toTypedArray()), reply("done"))
        rig.groupTurn(id, "look these up")
        val made = rig.finish(id, "done").currentMessages.flatMap { it.getTools() }
        made.take(allowed.size).forEach { assertFalse(it.input, it.approvalState is ToolApprovalState.Denied) }
        made.drop(allowed.size).forEach(::assertRefused)
        assertEquals(listOf("render_chart", "web_fetch", "web_fetch"), ran.sorted())
    }

    /**
     * Inside the tools, someone else's turn is never one he is present for, even a room bridged to
     * someone else that he typed in: no web_fetch writes, no keys, no My servers, no saved chart.
     */
    @Test
    fun toolsTreatSomeoneElsesTurnAsNotPresent() {
        val id = Uuid.random().toString()
        val his = me.rerere.rikkahub.data.ai.tools.ToolInvocationContext(callerConversationId = id)
        val others = his.copy(othersTurn = true)
        assertTrue("his own turn in the app", me.rerere.rikkahub.data.ai.mcp.control.isInteractiveCaller(his))
        assertFalse("someone else's", me.rerere.rikkahub.data.ai.mcp.control.isInteractiveCaller(others))
        assertTrue(me.rerere.rikkahub.data.ai.net.egressPolicyFor(listOf("192.168.1.10"), his).isMyServer("192.168.1.10"))
        assertEquals(
            "public hosts only",
            me.rerere.rikkahub.data.ai.net.EgressPolicy.PUBLIC_ONLY,
            me.rerere.rikkahub.data.ai.net.egressPolicyFor(listOf("192.168.1.10"), others),
        )
    }

    /** He opens the group's chat in the app and taps Re-run on a call that ran before this rule. */
    @Test
    fun rerunInGroupIsRefused() {
        val rig = rig(listOf("termux_run_command"), yolo = false)
        val done = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "termux_run_command",
            input = """{"command":"termux-sms-list"}""",
            output = listOf(UIMessagePart.Text("""{"stdout":"…"}""")),
            approvalState = ToolApprovalState.Approved,
        )
        val id = rig.groupChat(listOf(UIMessage.user("run it"), UIMessage.assistant("").copy(parts = listOf(done))))
        val result = rig.drive { rig.service.rerunTool(id, "call-1") }
        assertEquals(ChatService.RerunToolResult.Failure(refusal), result)
        assertTrue("never run", ran.isEmpty())
    }
}

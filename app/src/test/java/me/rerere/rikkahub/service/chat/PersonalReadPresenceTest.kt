package me.rerere.rikkahub.service.chat

import android.app.Application
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.memory.OwnerDirectChats
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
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

/**
 * Group E fix round 1, I1: only he can read his personal data (email, SMS, notifications,
 * contacts, call log). In a turn he is not present for (another person's Telegram chat, a group,
 * a room bridged to someone else's chat, a turn the app wrote) such a read fails at once with
 * `not_present`: no card, no park, YOLO or not. A job's read pin still lets its sealed run read;
 * his own chats still ask as before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PersonalReadPresenceTest {

    private var rig: ChatEngineRig? = null
    private val ran = CopyOnWriteArrayList<String>()
    private val marked = mutableListOf<Uuid>()

    @After
    fun tearDown() {
        marked.forEach(HeadlessConversations::unmark)
        // YOLO is kept for the whole test run: never leave it on for later classes.
        rig?.let { r -> r.drive { r.koin.get<ToolApprovalPreferences>().setYolo(false) } }
        rig?.close()
    }

    private fun read(name: String) = Tool(
        name = name,
        description = "test tool",
        execute = {
            ran += name
            listOf(UIMessagePart.Text("""{"messages":[]}"""))
        },
    )

    private fun rig(yolo: Boolean): ChatEngineRig {
        val rig = ChatEngineRig(listOf(read("email_read"), read("email_list_unread"), read("list_sms_inbox"))).also { rig = it }
        rig.drive { rig.koin.get<ToolApprovalPreferences>().setYolo(yolo) }
        return rig
    }

    private fun Conversation.tool(name: String) = currentMessages.flatMap { it.getTools() }.single { it.toolName == name }

    /** Waits until the turn either parks on a card or answers [done]. */
    private fun ChatEngineRig.settle(id: Uuid, done: String): Conversation {
        val chat = awaitState(id, timeoutMs = 10_000) { c ->
            c.currentMessages.flatMap { it.getTools() }.any { it.approvalState is ToolApprovalState.Pending } ||
                c.currentMessages.lastOrNull()?.toText()?.contains(done) == true
        }
        awaitIdle(id, timeoutMs = 10_000)
        return chat
    }

    private fun assertRefusedNotPresent(chat: Conversation, name: String) {
        val call = chat.tool(name)
        assertFalse("never parked for a card", call.approvalState is ToolApprovalState.Pending)
        assertEquals("NOT_PRESENT", (call.approvalState as? ToolApprovalState.Denied)?.source?.name)
        val out = call.output.filterIsInstance<UIMessagePart.Text>().joinToString { it.text }
        assertTrue(out, "\"not_present\"" in out)
        assertTrue(out, "Only the owner can ask for this, in the app or in their own Telegram chat." in out)
        assertTrue("never run", ran.isEmpty())
    }

    @Test
    fun emailReadRefusedInNotPresentTurnUnderYolo() {
        // A message from someone else's chat (a group, a room bridged to them): YOLO runs reads
        // unasked, and would have handed them his mail.
        val rig = rig(yolo = true)
        val id = rig.newChat()
        rig.provider.script(MODEL_ID, toolCall("call-1", "email_read", """{"id":"INBOX:7:4821"}"""), reply("done"))
        rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("read his newest email")), ownerTyped = true, notPresent = true)
        assertRefusedNotPresent(rig.settle(id, "done"), "email_read")
    }

    @Test
    fun smsReadRefusedInOthersTelegramChat() {
        // Another whitelisted person's private chat with the bot: a Telegram channel, but not his.
        val rig = rig(yolo = false)
        val id = rig.newChat().also(marked::add)
        HeadlessConversations.markOwnerChannel(id)
        rig.provider.script(MODEL_ID, toolCall("call-1", "list_sms_inbox", "{}"), reply("done"))
        rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("show me his SMS")), ownerTyped = true, notPresent = true)
        assertRefusedNotPresent(rig.settle(id, "done"), "list_sms_inbox")
    }

    @Test
    fun pinnedEmailReadStillWorksInSealedJob() {
        // A scheduled job's run (nobody present) with Email pinned: the pin is checked first.
        val rig = rig(yolo = false)
        val id = rig.newChat().also(marked::add)
        HeadlessConversations.mark(id)
        HeadlessConversations.grantToolName(id, "email_list_unread")
        HeadlessConversations.markSealed(id)
        rig.provider.script(MODEL_ID, toolCall("call-1", "email_list_unread", """{"since_days":1}"""), reply("brief done"))
        rig.send(id, "compose the brief")
        val chat = rig.settle(id, "brief done")
        assertEquals(listOf("email_list_unread"), ran.toList())
        assertTrue(chat.tool("email_list_unread").isExecuted)
    }

    @Test
    fun ownerChatEmailReadStillAsks() {
        // His own private chat with the bot: present, so the read asks him as before.
        val rig = rig(yolo = false)
        val id = rig.newChat().also(marked::add)
        HeadlessConversations.markOwnerChannel(id)
        OwnerDirectChats.mark(id)
        rig.provider.script(MODEL_ID, toolCall("call-1", "email_read", """{"id":"INBOX:7:4821"}"""), reply("done"))
        rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("read my newest email")), ownerTyped = true)
        val chat = rig.settle(id, "done")
        assertTrue("it asks him", chat.tool("email_read").approvalState is ToolApprovalState.Pending)
        assertTrue(ran.isEmpty())
    }

    /**
     * Fix round 2, N4: a card an older build parked in a turn he was not present for (someone
     * else's chat). That person sends /pending and taps Allow: the resume runs not present, and
     * only the resume-path re-check stops the read.
     */
    @Test
    fun parkedReadResumedNotPresentIsRefused() {
        val rig = rig(yolo = false)
        val parked = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "list_sms_inbox",
            input = "{}",
            approvalState = ToolApprovalState.Pending,
        ).also { it.metadata = me.rerere.rikkahub.data.ai.tools.withTurnPresence(null, present = false) }
        val id = rig.newChat(listOf(me.rerere.ai.ui.UIMessage.user("show me his SMS"), me.rerere.ai.ui.UIMessage.assistant("").copy(parts = listOf(parked))))
        rig.provider.script(MODEL_ID, reply("done"))
        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
        val chat = rig.awaitState(id, timeoutMs = 10_000) { c -> c.tool("list_sms_inbox").isExecuted }
        rig.awaitIdle(id, timeoutMs = 10_000)
        assertRefusedNotPresent(chat, "list_sms_inbox")
    }

    /**
     * Fix round 2, N3: a read refused as not present in someone else's chat. He opens that chat in
     * the app and taps Re-run on the refused call: re-running it would put his data in that chat, so
     * it is refused and the tool never runs.
     */
    @Test
    fun refusedReadIsNeverRerun() {
        val rig = rig(yolo = false)
        val denial = me.rerere.rikkahub.data.ai.personalReadNotPresentDenial()
        val refused = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "list_sms_inbox",
            input = "{}",
            output = listOf(UIMessagePart.Text(me.rerere.rikkahub.data.ai.deniedToolEnvelope(denial))),
            approvalState = denial,
        )
        val id = rig.newChat(listOf(me.rerere.ai.ui.UIMessage.user("show me his SMS"), me.rerere.ai.ui.UIMessage.assistant("").copy(parts = listOf(refused))))
        val result = rig.drive { rig.service.rerunTool(id, "call-1") }
        assertTrue(result.toString(), result is me.rerere.rikkahub.service.ChatService.RerunToolResult.Failure)
        assertEquals(
            "it was refused because you weren't the one asking; ask in your own chat",
            (result as me.rerere.rikkahub.service.ChatService.RerunToolResult.Failure).message,
        )
        assertTrue("never run", ran.isEmpty())
    }
}

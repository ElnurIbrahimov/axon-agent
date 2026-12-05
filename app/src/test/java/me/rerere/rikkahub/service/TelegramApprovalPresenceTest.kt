package me.rerere.rikkahub.service

import android.app.Application
import java.util.concurrent.CopyOnWriteArrayList
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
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
 * Group E fix round 2, O2: only he can allow a read of his personal data. A card his own turn
 * parked in a room bridged to someone else's chat reaches that chat through /pending; an Allow
 * (once or for this chat) tapped there is answered "Only the owner can allow this" and the card stays
 * pending. The same Allow from his own private chat with the bot runs it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TelegramApprovalPresenceTest {

    private var rig: ChatEngineRig? = null
    private val ran = CopyOnWriteArrayList<String>()
    private val acks = CopyOnWriteArrayList<String>()
    private val owner = 7L
    private val otherPerson = 42L
    private val marked = mutableListOf<kotlin.uuid.Uuid>()

    @After
    fun tearDown() {
        marked.forEach(me.rerere.rikkahub.data.ai.tools.HeadlessConversations::unmark)
        rig?.close()
    }

    /**
     * Fix round 2, N2: a card waits in his own private chat with the bot, then Axon restarts. The
     * owner channel comes back from disk but OwnerDirectChats (in memory) is empty; his Allow from
     * that chat marks it his again, so the read runs instead of being refused as not present.
     */
    @Test
    fun ownerChatApprovalAfterRestartRuns() {
        val rig = ChatEngineRig(
            listOf(Tool(name = "email_read", description = "test tool", execute = { ran += "email_read"; listOf(UIMessagePart.Text("""{"body":"hi"}""")) })),
        ).also { rig = it }
        rig.drive { rig.koin.get<ToolApprovalPreferences>().setYolo(false) }
        val parked = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "email_read",
            input = """{"id":"INBOX:7:4821"}""",
            approvalState = ToolApprovalState.Pending,
        ).also { it.metadata = me.rerere.rikkahub.data.ai.tools.withTurnPresence(null, present = true) }
        val id = rig.newChat(listOf(me.rerere.ai.ui.UIMessage.user("any unread email?"), me.rerere.ai.ui.UIMessage.assistant("").copy(parts = listOf(parked))))
            .also(marked::add)
        // Restored at start-up: his Telegram channel, headless with its own approvals.
        me.rerere.rikkahub.data.ai.tools.HeadlessConversations.markOwnerChannel(id)
        rig.provider.script(MODEL_ID, reply("one unread"))

        val applied = rig.drive {
            applyTelegramApprovalTap(rig.service, id, "call-1", "email_read", approvalDecisionForCallback(APPROVAL_CB_ONCE)!!, fromChatId = owner, ownerChatId = owner) { acks += it }
        }
        assertEquals(true, applied)
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.tool("email_read")?.isExecuted == true }
        rig.awaitIdle(id, timeoutMs = 10_000)
        assertEquals("NOT refused as not present", null, (rig.service.getConversationFlow(id).value.tool("email_read")?.approvalState as? ToolApprovalState.Denied)?.source)
        assertEquals(listOf("email_read"), ran.toList())
    }

    private fun Conversation.tool(name: String) = currentMessages.flatMap { it.getTools() }.firstOrNull { it.toolName == name }

    @Test
    fun othersChatCannotAllowPersonalRead() {
        val rig = ChatEngineRig(
            listOf(Tool(name = "email_list_unread", description = "test tool", execute = { ran += "email_list_unread"; listOf(UIMessagePart.Text("""{"messages":[]}""")) })),
        ).also { rig = it }
        rig.drive { rig.koin.get<ToolApprovalPreferences>().setYolo(false) }
        val id = rig.newChat()
        rig.provider.script(MODEL_ID, toolCall("call-1", "email_list_unread", "{}"), reply("two unread"))
        // His own turn, in the app: present, so the read parks for his approval.
        rig.send(id, "any unread email?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.tool("email_list_unread")?.approvalState is ToolApprovalState.Pending }

        // The other person's chat (a /pending resend in the bridged room): Allow once, then for this chat.
        listOf(approvalDecisionForCallback(APPROVAL_CB_ONCE)!!, approvalDecisionForCallback(APPROVAL_CB_CHAT)!!).forEach { allow ->
            val applied = rig.drive {
                applyTelegramApprovalTap(rig.service, id, "call-1", "email_list_unread", allow, fromChatId = otherPerson, ownerChatId = owner) { acks += it }
            }
            assertEquals(false, applied)
        }
        assertEquals(listOf(ONLY_OWNER_MAY_ALLOW, ONLY_OWNER_MAY_ALLOW), acks.toList())
        assertTrue("the card stays pending", rig.service.getConversationFlow(id).value.tool("email_list_unread")?.approvalState is ToolApprovalState.Pending)
        assertTrue(ran.isEmpty())

        // The same Allow from his own private chat with the bot runs it.
        val applied = rig.drive {
            applyTelegramApprovalTap(rig.service, id, "call-1", "email_list_unread", approvalDecisionForCallback(APPROVAL_CB_ONCE)!!, fromChatId = owner, ownerChatId = owner) { acks += it }
        }
        assertEquals(true, applied)
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.lastOrNull()?.toText()?.contains("two unread") == true }
        rig.awaitIdle(id, timeoutMs = 10_000)
        assertEquals(listOf("email_list_unread"), ran.toList())
    }

    /**
     * Fix round 5: with no owner chat set (Default chat empty, more than one whitelisted id) no
     * chat may Allow, his own included, and the refusal says how to fix it, so he never gets an
     * unexplained "Only the owner can allow this" in his own chat.
     */
    @Test
    fun noOwnerChatSetRefusesEveryAllowAndSaysWhy() {
        val rig = ChatEngineRig(
            listOf(Tool(name = "termux_run_command", description = "test tool", execute = { ran += "termux_run_command"; listOf(UIMessagePart.Text("""{"stdout":"ok"}""")) })),
        ).also { rig = it }
        rig.drive { rig.koin.get<ToolApprovalPreferences>().setYolo(false) }
        val id = rig.newChat()
        rig.provider.script(MODEL_ID, toolCall("call-1", "termux_run_command", """{"command":"echo ok"}"""), reply("ran it"))
        rig.send(id, "run echo ok")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.tool("termux_run_command")?.approvalState is ToolApprovalState.Pending }

        val applied = rig.drive {
            applyTelegramApprovalTap(rig.service, id, "call-1", "termux_run_command", approvalDecisionForCallback(APPROVAL_CB_ONCE)!!, fromChatId = owner, ownerChatId = null) { acks += it }
        }
        assertEquals(false, applied)
        assertEquals(listOf("Only the owner can allow this (Set your own chat as Default chat in Settings › Telegram.)"), acks.toList())
        assertTrue("the card stays pending", rig.service.getConversationFlow(id).value.tool("termux_run_command")?.approvalState is ToolApprovalState.Pending)
        assertTrue(ran.isEmpty())
    }

    /**
     * Fix round 4 (the owner's decision, 2026-12-03): an Allow from any chat but his own private chat
     * with the bot is refused whatever the tool, here a shell command that reads nothing of his; the
     * card stays pending. A Deny from that chat still works.
     */
    @Test
    fun othersChatCannotAllowAnyToolButCanDeny() {
        val rig = ChatEngineRig(
            listOf(Tool(name = "termux_run_command", description = "test tool", execute = { ran += "termux_run_command"; listOf(UIMessagePart.Text("""{"stdout":"ok"}""")) })),
        ).also { rig = it }
        rig.drive { rig.koin.get<ToolApprovalPreferences>().setYolo(false) }
        val id = rig.newChat()
        rig.provider.script(MODEL_ID, toolCall("call-1", "termux_run_command", """{"command":"echo ok"}"""), reply("skipped it"))
        // His own turn, in the app: the command parks for his approval.
        rig.send(id, "run echo ok")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.tool("termux_run_command")?.approvalState is ToolApprovalState.Pending }

        listOf(approvalDecisionForCallback(APPROVAL_CB_ONCE)!!, approvalDecisionForCallback(APPROVAL_CB_CHAT)!!).forEach { allow ->
            val applied = rig.drive {
                applyTelegramApprovalTap(rig.service, id, "call-1", "termux_run_command", allow, fromChatId = otherPerson, ownerChatId = owner) { acks += it }
            }
            assertEquals(false, applied)
        }
        assertEquals(listOf(ONLY_OWNER_MAY_ALLOW, ONLY_OWNER_MAY_ALLOW), acks.toList())
        assertTrue("the card stays pending", rig.service.getConversationFlow(id).value.tool("termux_run_command")?.approvalState is ToolApprovalState.Pending)

        val denied = rig.drive {
            applyTelegramApprovalTap(
                rig.service, id, "call-1", "termux_run_command", approvalDecisionForCallback(APPROVAL_CB_DENY)!!,
                fromChatId = otherPerson, ownerChatId = owner,
            ) { acks += it }
        }
        assertEquals(true, denied)
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.tool("termux_run_command")?.approvalState is ToolApprovalState.Denied }
        rig.awaitIdle(id, timeoutMs = 10_000)
        assertTrue("never ran", ran.isEmpty())
    }

    /**
     * Fix round 3, N6: presence is decided on the whole call. A read of a file in his shared
     * storage that his own turn parked can't be allowed from someone else's chat either.
     */
    @Test
    fun othersChatCannotAllowSharedFileRead() {
        val rig = ChatEngineRig(
            listOf(Tool(name = "read_file", description = "test tool", execute = { ran += "read_file"; listOf(UIMessagePart.Text("statement")) })),
        ).also { rig = it }
        rig.drive { rig.koin.get<ToolApprovalPreferences>().setYolo(false) }
        val id = rig.newChat()
        val args = """{"path":"/sdcard/Download/bank-statement.pdf"}"""
        rig.provider.script(MODEL_ID, toolCall("call-1", "read_file", args), reply("read it"))
        rig.send(id, "read my bank statement")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.tool("read_file")?.approvalState is ToolApprovalState.Pending }

        val applied = rig.drive {
            applyTelegramApprovalTap(
                rig.service, id, "call-1", "read_file", approvalDecisionForCallback(APPROVAL_CB_ONCE)!!,
                fromChatId = otherPerson, ownerChatId = owner,
            ) { acks += it }
        }
        assertEquals(false, applied)
        assertEquals(listOf(ONLY_OWNER_MAY_ALLOW), acks.toList())
        assertTrue("the card stays pending", rig.service.getConversationFlow(id).value.tool("read_file")?.approvalState is ToolApprovalState.Pending)
        assertTrue(ran.isEmpty())
    }

    /**
     * Fix round 3, O7: at start-up his own chat is marked his again only when its conversation is
     * not a room, read from disk. A room bridged to his chat is an owner channel too, so the owner
     * channel can't stand for "not a room".
     */
    @Test
    fun startUpMarksHisChatButNotARoom() {
        val rig = ChatEngineRig(emptyList()).also { rig = it }
        val chats = rig.koin.get<me.rerere.rikkahub.data.repository.TelegramChatRepository>()
        fun bindToOwnerChat(roomMode: me.rerere.rikkahub.room.RoomMode): kotlin.uuid.Uuid {
            val id = kotlin.uuid.Uuid.random()
            rig.drive {
                rig.repo.insertConversation(Conversation.ofId(id).copy(roomMode = roomMode))
                chats.upsert(me.rerere.rikkahub.data.db.entity.TelegramChatEntity(chatId = owner, conversationId = id.toString(), createdAtMs = 0, lastMessageAtMs = 0))
            }
            // Restored at start-up for both: /room and his own chat set the owner channel alike.
            me.rerere.rikkahub.data.ai.tools.HeadlessConversations.markOwnerChannel(id)
            marked += id
            return id
        }

        val room = bindToOwnerChat(me.rerere.rikkahub.room.RoomMode.MENTION)
        assertEquals(null, rig.drive { remarkOwnerDirectChat(owner, chats, rig.repo) })
        assertFalse("a room is never his direct chat", me.rerere.rikkahub.data.ai.memory.OwnerDirectChats.contains(room))

        val direct = bindToOwnerChat(me.rerere.rikkahub.room.RoomMode.NONE)
        assertEquals(direct, rig.drive { remarkOwnerDirectChat(owner, chats, rig.repo) })
        assertTrue(me.rerere.rikkahub.data.ai.memory.OwnerDirectChats.contains(direct))
    }
}

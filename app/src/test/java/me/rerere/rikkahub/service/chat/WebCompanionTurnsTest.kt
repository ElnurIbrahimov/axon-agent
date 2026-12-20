package me.rerere.rikkahub.service.chat

import android.app.Application
import kotlin.uuid.Uuid
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.testsupport.SourcePin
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
 * YOLO is the owner's switch on his phone: a turn the web companion started or resumed runs as if
 * it were off, and his own next message from the app gives it back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebCompanionTurnsTest {

    private var rig: ChatEngineRig? = null
    private val marked = mutableListOf<Uuid>()

    @After
    fun tearDown() {
        marked.forEach(WebCompanionTurns::clear)
        // The YOLO switch is kept for the whole test run: a test that left it on made the approval
        // tests of every later class run their tools unasked.
        rig?.let { r -> r.drive { r.koin.get<ToolApprovalPreferences>().setYolo(false) } }
        rig?.close()
    }

    @Test
    fun `a mark is per chat and clears`() {
        val web = Uuid.random().also(marked::add)
        val other = Uuid.random()
        WebCompanionTurns.mark(web)
        assertTrue(WebCompanionTurns.isWebTurn(web))
        assertFalse(WebCompanionTurns.isWebTurn(other))
        WebCompanionTurns.clear(web)
        assertFalse(WebCompanionTurns.isWebTurn(web))
    }

    @Test
    fun `under YOLO a turn the web companion started still asks`() {
        val rig = yoloRig()
        val id = rig.newChat().also(marked::add)
        rig.provider.script(MODEL_ID, toolCall("call-1", "send_note", "{}"), reply("done"))
        WebCompanionTurns.mark(id)
        rig.drive { rig.service.sendMessage(id, listOf(UIMessagePart.Text("send it"))) }
        val chat = rig.awaitState(id) { c ->
            c.currentMessages.flatMap { it.getTools() }.any { it.approvalState is ToolApprovalState.Pending }
        }
        assertFalse(chat.currentMessages.flatMap { it.getTools() }.any { it.isExecuted })
    }

    @Test
    fun `a browser turn keeps its mark when he types on the phone while it runs`() {
        val rig = yoloRig()
        val id = rig.newChat().also(marked::add)
        // The browser's turn pauses as its call starts; his phone message is the turn after it.
        rig.provider.script(MODEL_ID, toolCall("call-1", "send_note", "{}").copy(pauseAfterChunk = 0), reply("done"), reply("ok"))
        WebCompanionTurns.mark(id)
        rig.drive { rig.service.sendMessage(id, listOf(UIMessagePart.Text("send it")), webTurn = true) }
        val gate = rig.provider.gate(MODEL_ID, 1)
        rig.awaitGate(gate)
        rig.drive { rig.service.sendMessage(id, listOf(UIMessagePart.Text("one more thing")), ownerTyped = true) }
        gate.release()
        // The running turn is still the browser's: its call asks, YOLO or not.
        val chat = rig.awaitState(id) { c ->
            c.currentMessages.flatMap { it.getTools() }.any { it.approvalState is ToolApprovalState.Pending }
        }
        assertFalse(chat.currentMessages.flatMap { it.getTools() }.any { it.isExecuted })
        // It has ended (parked on the card): his own turn starts without the mark.
        rig.awaitIdle(id)
        rig.awaitValue(what = { "the ended turn kept the mark" }) { true.takeIf { !WebCompanionTurns.isWebTurn(id) } }
    }

    @Test
    fun `his own next message from the app gives YOLO back`() {
        val rig = yoloRig()
        val id = rig.newChat().also(marked::add)
        rig.provider.script(MODEL_ID, toolCall("call-1", "send_note", "{}"), reply("done"))
        WebCompanionTurns.mark(id)
        // The composer's send (ChatVM passes ownerTyped).
        rig.drive { rig.service.sendMessage(id, listOf(UIMessagePart.Text("send it")), ownerTyped = true) }
        val chat = rig.awaitIdle(id)
        assertFalse(WebCompanionTurns.isWebTurn(id))
        assertTrue(chat.currentMessages.flatMap { it.getTools() }.single().isExecuted)
    }

    @Test
    fun `an internal report into a marked chat keeps the web mark`() {
        val rig = yoloRig()
        val id = rig.newChat().also(marked::add)
        rig.provider.script(MODEL_ID, reply("noted"), reply("noted"))
        WebCompanionTurns.mark(id)
        // An automation's prompt arrives the way ExternalAutomationDispatcher sends it.
        rig.drive {
            rig.service.sendMessage(
                id, listOf(UIMessagePart.Text("automation: summarise")), appOrigin = me.rerere.rikkahub.service.AppOrigin.AUTOMATION,
            )
        }
        rig.awaitIdle(id)
        assertTrue("an automation", WebCompanionTurns.isWebTurn(id))
        // Any other internal send (a job, a run reporting back) leaves it too.
        rig.drive { rig.service.sendMessage(id, listOf(UIMessagePart.Text("the run finished"))) }
        rig.awaitIdle(id)
        assertTrue("an internal send", WebCompanionTurns.isWebTurn(id))
    }

    @Test
    fun `a note he types while a web turn waits clears the mark`() {
        val rig = yoloRig()
        val id = rig.newChat().also(marked::add)
        rig.provider.script(MODEL_ID, toolCall("call-1", "send_note", "{}"), reply("ok, not sending"))
        WebCompanionTurns.mark(id)
        rig.drive { rig.service.sendMessage(id, listOf(UIMessagePart.Text("send it"))) }
        rig.awaitState(id) { c -> c.currentMessages.flatMap { it.getTools() }.any { it.approvalState is ToolApprovalState.Pending } }
        // Waiting: the turn that parked on the card has ended (a running one keeps its mark, B9).
        rig.awaitIdle(id)
        // The composer steers a running or waiting turn instead of queueing a message.
        assertTrue(rig.drive { rig.service.steer(id, "no, do not send it") })
        assertFalse(WebCompanionTurns.isWebTurn(id))
        rig.awaitIdle(id)
    }

    @Test
    fun `his taps in the app clear the mark too, a run reporting back does not`() {
        val receiver = SourcePin.text("app/src/main/java/me/rerere/rikkahub/service/ExecDoneReceiver.kt")
        assertTrue("Continue under a finished command", SourcePin.contains(receiver, "appOrigin = AppOrigin.TERMUX, ownerTyped = true)"))
        // A note left after the last step: behaviour-tested in web/routes/WebParityEngineTest (his note
        // gives YOLO back, the browser's keeps the mark).
        val vm = SourcePin.stripComments(SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatVM.kt"))
        for (fn in listOf("fun handleMessageEdit(", "fun regenerateAtMessage(", "fun askRoomMemberInstead(", "fun continueLastReply(")) {
            val body = vm.substringAfter(fn).substringBefore("\n    }\n")
            assertTrue("$fn clears the mark", "WebCompanionTurns.clear(_conversationId)" in body)
        }
        val engine = SourcePin.stripComments(SourcePin.text("app/src/main/java/me/rerere/rikkahub/subagent/SubAgentEngine.kt"))
        assertFalse("a run reporting back", "ownerTyped" in engine)
    }

    // ---- Group M fix round 3, N7: the not-present mark travels with a parked call's resume ----------

    private val READ_PROBE = "get_time_info"
    private val seenPresence = mutableListOf<Boolean>()
    private var probeChat: Uuid? = null

    /** A probe that records whether its run is marked not present; [ask] makes it park for approval. */
    private fun probe(name: String, ask: Boolean) = Tool(
        name = name,
        description = "test tool",
        needsApproval = { ask },
        execute = {
            seenPresence += me.rerere.rikkahub.data.ai.tools.HeadlessConversations.inAppTurn(probeChat!!)
            listOf(UIMessagePart.Text("ok"))
        },
    )

    private fun presenceRig(): ChatEngineRig {
        // get_time_info is a classified read, so it runs unasked; an unclassified name asks.
        val rig = ChatEngineRig(listOf(probe("probe_ask", ask = true), probe(READ_PROBE, ask = false), probe("ask_user", ask = true))).also { rig = it }
        // YOLO off whatever ran before: probe_ask must park for approval.
        rig.drive { rig.koin.get<ToolApprovalPreferences>().setYolo(false) }
        return rig
    }

    private fun ChatEngineRig.awaitPending(id: Uuid) = awaitState(id) { c ->
        c.currentMessages.flatMap { it.getTools() }.any { it.approvalState is ToolApprovalState.Pending }
    }

    private fun ChatEngineRig.awaitReply(id: Uuid, text: String) {
        awaitState(id, timeoutMs = 10_000) { it.currentMessages.lastOrNull()?.toText()?.contains(text) == true }
        awaitIdle(id)
    }

    @Test
    fun groupTurnStaysNotPresentAfterApprovalResume() {
        val rig = presenceRig()
        val id = rig.newChat().also { probeChat = it }
        rig.provider.script(MODEL_ID, toolCall("call-1", "probe_ask", "{}"), reply("done"))
        rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("from the group")), ownerTyped = true, notPresent = true)
        rig.awaitPending(id)
        // Allow on the Telegram card (any whitelisted tapper): the resumed call still runs not present.
        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
        rig.awaitReply(id, "done")
        assertEquals(listOf(true), seenPresence)
        assertFalse(me.rerere.rikkahub.data.ai.tools.HeadlessConversations.inAppTurn(id))

        // His own turn's resume stays present.
        rig.provider.script(MODEL_ID, toolCall("call-2", "probe_ask", "{}"), reply("fine"))
        rig.send(id, "mine")
        rig.awaitPending(id)
        rig.drive { rig.service.handleToolApproval(id, "call-2", approved = true) }
        rig.awaitReply(id, "fine")
        assertEquals(listOf(true, false), seenPresence)
    }

    @Test
    fun groupTurnStaysNotPresentAfterAskUserAutoDeny() {
        val rig = presenceRig()
        val id = rig.newChat().also { probeChat = it }
        // ask_user with no questions parks; the bridge denies it by itself; the turn goes on.
        rig.provider.script(MODEL_ID, toolCall("call-1", "ask_user", "{}"), toolCall("call-2", READ_PROBE, "{}"), reply("done"))
        rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("ask first, then fetch")), ownerTyped = true, notPresent = true)
        rig.awaitPending(id)
        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = false, reason = "ask_user had no questions") }
        rig.awaitReply(id, "done")
        assertEquals(listOf(true), seenPresence)
    }

    @Test
    fun notPresentSurvivesRestartWithParkedCall() {
        val rig = presenceRig()
        val id = rig.newChat().also { probeChat = it }
        rig.provider.script(MODEL_ID, toolCall("call-1", "probe_ask", "{}"), reply("done"))
        rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("from the group")), ownerTyped = true, notPresent = true)
        rig.awaitPending(id)
        // The parked call is saved with its turn's presence: what a restart reads back. The stamped
        // copy can land on disk a moment after the call parks, so wait for it (not a fixed sleep).
        val saved = rig.awaitValue {
            rig.persisted(id)?.takeIf { chat ->
                chat.currentMessages.flatMap { it.getTools() }
                    .any { it.toolCallId == "call-1" && me.rerere.rikkahub.data.ai.tools.turnPresence(it) != null }
            }
        }
        val parked = saved.currentMessages.flatMap { it.getTools() }.single { it.toolCallId == "call-1" }
        assertEquals(false, me.rerere.rikkahub.data.ai.tools.turnPresence(parked))

        // A chat that comes back from disk with that parked call (no memory of the turn) resumes it
        // not present; the turn's scripted "done" is still to come.
        val restored = rig.newChat(history = saved.currentMessages).also { probeChat = it }
        rig.drive { rig.service.handleToolApproval(restored, "call-1", approved = true) }
        rig.awaitReply(restored, "done")
        assertEquals(listOf(true), seenPresence)
    }

    /**
     * Group M fix round 2, N2: a group's (or a second person's) Telegram message is not present for
     * its whole job, however long it waited in the queue: the flag rides on the queued message, so
     * the handler giving up after 10 minutes (and clearing what it held) can't make it present.
     */
    @Test
    fun groupMessageStaysNotPresentAfterHandlerTimeout() {
        // A classified read, so it runs unasked whatever YOLO an earlier test left (an unclassified
        // name asks, and this test then passed only after a test that turned YOLO on).
        val rig = presenceRig()
        val id = rig.newChat().also { probeChat = it }
        rig.provider.script(MODEL_ID, toolCall("call-1", READ_PROBE, "{}"), reply("done"))
        // No handler holds anything here: as after the Telegram handler stopped waiting.
        rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("from the group")), ownerTyped = true, notPresent = true)
        rig.awaitReply(id, "done")
        assertEquals(listOf(true), seenPresence)
        assertFalse("only during its own job", me.rerere.rikkahub.data.ai.tools.HeadlessConversations.inAppTurn(id))

        // His own next message in the same chat is present.
        rig.provider.script(MODEL_ID, toolCall("call-2", READ_PROBE, "{}"), reply("fine"))
        rig.send(id, "mine")
        rig.awaitReply(id, "fine")
        assertEquals(listOf(true, false), seenPresence)
    }

    @Test
    fun `only what he types in the app or on Telegram clears the mark`() {
        val vm = SourcePin.stripComments(SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatVM.kt"))
        assertEquals("the composer's two sends", 2, Regex("""ownerTyped = true""").findAll(vm).count())
        val telegram = SourcePin.text("app/src/main/java/me/rerere/rikkahub/service/TelegramBotService.kt")
        // Group M fix rounds 1-2, m2/N2: a message from a chat other than his own private chat with
        // the bot carries the not-present flag on the queued message itself (no My servers, writes or
        // keys during its own job), not on the handler, which may stop waiting before the turn runs.
        // Wave 2 (A1), wave 6: someone else's message also carries their Telegram name; his own lines do not.
        assertTrue(SourcePin.contains(telegram, "chatService.sendMessageForTurn(\nconvId, parts, ownerTyped = true, notPresent = othersChat,\nsenderName = telegramSenderNameFor(m, cfg.ownerChatId()),\nticket = turn.ticket,\n)"))
        assertTrue(SourcePin.contains(telegram, "val othersChat = m.chatId != cfg.ownerChatId()"))
        assertFalse("the handler holds no mark", SourcePin.contains(telegram, "HeadlessConversations.beginAppTurn("))
        assertTrue(SourcePin.contains(telegram, "if (!isRoom && m.chatId == cfg.ownerChatId()) me.rerere.rikkahub.data.ai.memory.OwnerDirectChats.mark(convId)"))
        val service = SourcePin.stripComments(SourcePin.text("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt"))
        val voice = service.substringAfter("fun enqueueVoiceMessage(").substringBefore("\n    }\n")
        assertTrue("his voice in the app", "WebCompanionTurns.clear(conversationId)" in voice)
    }

    @Test
    fun `every web path that starts or resumes a turn marks the chat first`() {
        val routes = SourcePin.stripComments(SourcePin.text("app/src/main/java/me/rerere/rikkahub/web/routes/ConversationRoutes.kt"))
        fun route(path: String): String = routes.substringAfter("post(\"$path\")").substringBefore("\n        post(")
        fun assertMarkedBefore(path: String, call: String) {
            val body = route(path)
            val mark = body.indexOf("WebCompanionTurns.mark(uuid)")
            val starts = body.indexOf(call)
            assertTrue("$path calls $call", starts >= 0)
            assertTrue("$path marks the chat before $call", mark in 0 until starts)
        }
        assertMarkedBefore("/{id}/messages", "chatService.sendMessage(")
        assertFalse("the browser's message is not his typing", route("/{id}/messages").contains("ownerTyped"))
        assertMarkedBefore("/{id}/messages/{messageId}/edit", "chatService.editMessage(")
        assertMarkedBefore("/{id}/regenerate", "chatService.regenerateAtMessage(")
        assertMarkedBefore("/{id}/tool-approval", "chatService.handleToolApproval(")
        // A sub-agent the web turn dispatches inherits no web tools from YOLO either.
        val engine = SourcePin.text("app/src/main/java/me/rerere/rikkahub/subagent/SubAgentEngine.kt")
        assertTrue(SourcePin.contains(engine, "!me.rerere.rikkahub.service.chat.WebCompanionTurns.isWebTurn(parent)"))
    }

    private fun yoloRig(): ChatEngineRig {
        val tool = Tool(
            name = "send_note",
            description = "test tool",
            needsApproval = { true },
            execute = { listOf(UIMessagePart.Text("sent")) },
        )
        val rig = ChatEngineRig(listOf(tool)).also { rig = it }
        rig.drive { rig.koin.get<ToolApprovalPreferences>().setYolo(true) }
        return rig
    }
}

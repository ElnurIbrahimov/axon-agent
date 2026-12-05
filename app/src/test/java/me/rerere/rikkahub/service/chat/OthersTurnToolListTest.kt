package me.rerere.rikkahub.service.chat

import android.app.Application
import kotlin.uuid.Uuid
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.memory.OwnerDirectChats
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.TelegramOwnerChat
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.TelegramChatRepository
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.service.AppOrigin
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Group E fix round 4 (the owner's decision, 2026-12-03): when someone other than him talks to Axon (a
 * group, another person's private chat with the bot, a room bridged to one) the model is offered
 * only the safe list: chat, a web search, public pages, the weather, a chart, the time and its own
 * task list; tool_search finds nothing else there. His own bot chat, the app, and the app's own
 * turns in his conversations (a standup in a room bridged to nobody, Termux "Continue" in his own
 * chat) keep the list they had.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OthersTurnToolListTest {

    private var rig: ChatEngineRig? = null
    private val owner = 7L
    private val otherPerson = 42L
    private val group = -100_555L
    private val marked = mutableListOf<Uuid>()
    private val ownerLookup = TelegramOwnerChat.lookup

    @After
    fun tearDown() {
        TelegramOwnerChat.lookup = ownerLookup
        marked.forEach(HeadlessConversations::unmark)
        rig?.close()
    }

    /** Real tool names, safe and not, offered as the assistant's local tools. */
    private val offered = listOf(
        "search_web", "web_fetch", "web_extract", "scrape_web", "get_weather", "render_chart", "get_time_info",
        "read_file", "show_image", "share", "clipboard_tool", "list_sms_inbox", "telegram_send_document",
        "termux_run_command", "ssh_upload", "subagent_dispatch", "generate_image", "deep_research", "make_document",
        "schedule_job", "set_alarm", "calendar_add_event", "run_js", "tap",
    )

    /** What someone else's turn sees: the safe tools among them, plus the task list the loop adds. */
    private val safeOffered = listOf("get_time_info", "get_weather", "render_chart", "search_web", "update_plan", "web_extract", "web_fetch")

    /** The list his turns saw before the safe list existed (memory on, tool search off), as recorded then. */
    private val fullList = listOf(
        "memory_tool", "memory_search", "commitments",
    ) + offered + "update_plan"

    private val ran = java.util.concurrent.CopyOnWriteArrayList<String>()

    private fun rig(toolSearch: Boolean = false, fastPath: Boolean = false, names: List<String> = offered): ChatEngineRig = ChatEngineRig(
        names.map { name ->
            Tool(name = name, description = "test tool $name", execute = { ran += name; listOf(UIMessagePart.Text("""{"percent":80,"charging":false}""")) })
        },
    ) { s -> s.copy(assistants = s.assistants.map { it.copy(toolSearchEnabled = toolSearch, enableMemory = true, fastPathRouterEnabled = fastPath) }) }
        .also { rig = it }
        .also { TelegramOwnerChat.lookup = { owner } }

    /** A conversation bound to [chatIds], as TelegramBotService (or /room) leaves it. */
    private fun ChatEngineRig.boundChat(vararg chatIds: Long, room: Boolean = false): Uuid {
        val id = newChat()
        drive {
            if (room) {
                service.updateConversationState(id) { c -> c.copy(roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId) }
                service.persistLiveState(id)
            }
            val chats = koin.get<TelegramChatRepository>()
            chatIds.forEach { chats.upsert(TelegramChatEntity(chatId = it, conversationId = id.toString(), createdAtMs = 0, lastMessageAtMs = 0)) }
        }
        // A plain bot chat is an owner channel (headless, its own approvals); a room is not marked.
        if (!room && chatIds.isNotEmpty()) HeadlessConversations.markOwnerChannel(id).also { marked += id }
        return id
    }

    private fun ChatEngineRig.finish(id: Uuid, done: String): Conversation {
        val chat = awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.lastOrNull()?.toText()?.contains(done) == true }
        awaitIdle(id, timeoutMs = 10_000)
        return chat
    }

    /** The tools the first model request of the turn carried. */
    private fun ChatEngineRig.toolsSeen(): List<String> = provider.requests.first { it.streamed }.toolNames

    /** A message someone else wrote in a Telegram chat bound to [id] (TelegramBotService's call). */
    private fun ChatEngineRig.othersMessage(id: Uuid, text: String) {
        service.sendMessageForTurn(id, listOf(UIMessagePart.Text(text)), ownerTyped = true, notPresent = true)
    }

    @Test
    fun groupChatSeesOnlyTheSafeList() {
        val rig = rig()
        val id = rig.boundChat(group)
        rig.provider.script(MODEL_ID, reply("ok"))
        rig.othersMessage(id, "hi all")
        rig.finish(id, "ok")
        assertEquals(safeOffered, rig.toolsSeen().sorted())
    }

    @Test
    fun anotherPersonsChatSeesOnlyTheSafeList() {
        val rig = rig()
        val id = rig.boundChat(otherPerson)
        rig.provider.script(MODEL_ID, reply("ok"))
        rig.othersMessage(id, "hello")
        rig.finish(id, "ok")
        assertEquals(safeOffered, rig.toolsSeen().sorted())
    }

    /** /room bridged this room to his chat and to someone else's: any chat not his counts. */
    @Test
    fun roomBridgedToSomeoneElseSeesOnlyTheSafeList() {
        val rig = rig()
        val id = rig.boundChat(owner, otherPerson, room = true)
        rig.provider.script(MODEL_ID, reply("ok"))
        rig.othersMessage(id, "hey room")
        rig.finish(id, "ok")
        assertEquals(safeOffered, rig.toolsSeen().sorted())
    }

    /** With no owner chat set, no Telegram chat is his (fail closed). */
    @Test
    fun noOwnerChatSetCountsAsSomeoneElse() {
        val rig = rig()
        TelegramOwnerChat.lookup = { null }
        val id = rig.boundChat(owner)
        rig.provider.script(MODEL_ID, reply("ok"))
        rig.othersMessage(id, "hello")
        rig.finish(id, "ok")
        assertEquals(safeOffered, rig.toolsSeen().sorted())
    }

    @Test
    fun toolSearchFindsOnlySafeToolsForSomeoneElse() {
        val rig = rig(toolSearch = true)
        val id = rig.boundChat(group)
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "tool_search", """{"query":"file image photo telegram termux ssh job sms alarm calendar share tap weather chart web"}"""),
            reply("done"),
        )
        rig.othersMessage(id, "what can you do?")
        val chat = rig.finish(id, "done")
        val output = chat.currentMessages.flatMap { it.getTools() }.single { it.toolName == "tool_search" }
            .output.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        val found = (Json.parseToJsonElement(output) as JsonObject)["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertTrue("found something: $output", found.isNotEmpty())
        assertTrue("only safe tools: $found", safeOffered.containsAll(found))
        rig.provider.requests.filter { it.streamed }.forEach { request ->
            assertTrue("offered: ${request.toolNames}", (safeOffered + "tool_search").containsAll(request.toolNames))
        }
    }

    private val othersLine = "You are talking with someone other than the phone's owner."

    /** Everything the turn's first request carried, the system prompt included. */
    private fun ChatEngineRig.sentText(): String = provider.requests.first { it.streamed }.messages.joinToString("\n") { it.toText() }

    @Test
    fun theModelIsToldSomeoneElseIsTalking() {
        val rig = rig()
        val id = rig.boundChat(group)
        rig.provider.script(MODEL_ID, reply("ok"))
        rig.othersMessage(id, "hi all")
        rig.finish(id, "ok")
        val sent = rig.sentText()
        assertTrue(sent, sent.contains("$othersLine Here you may only chat, search the web, read public web pages, check the weather and draw charts."))
    }

    @Test
    fun hisOwnTurnHasNoSuchLine() {
        val rig = rig()
        val id = rig.newChat()
        rig.provider.script(MODEL_ID, reply("ok"))
        rig.send(id, "hi")
        rig.finish(id, "ok")
        val sent = rig.sentText()
        assertTrue(sent, !sent.contains(othersLine))
    }

    private val memory = "Sam keeps the spare house key under the blue flower pot"

    /** A memory of his, for the assistant and in the shared pool. */
    private fun ChatEngineRig.remember(text: String) = drive {
        val memories = koin.get<me.rerere.rikkahub.data.repository.MemoryRepository>()
        val assistant = me.rerere.rikkahub.data.datastore.loadedSettings(settings.settingsFlow).assistants.first()
        memories.addMemory(assistant.id.toString(), text)
        memories.addMemory(me.rerere.rikkahub.data.repository.MemoryRepository.GLOBAL_MEMORY_ID, text)
    }

    /** His memories are his data: none of them reaches the prompt of someone else's turn. */
    @Test
    fun hisMemoriesStayOutOfSomeoneElsesTurn() {
        val rig = rig()
        rig.remember(memory)
        val id = rig.boundChat(group)
        rig.provider.script(MODEL_ID, reply("ok"))
        rig.othersMessage(id, "where does Sam keep the spare house key?")
        rig.finish(id, "ok")
        val sent = rig.sentText()
        assertTrue(sent, !sent.contains("blue flower pot"))
    }

    @Test
    fun hisOwnTurnStillRecallsHisMemories() {
        val rig = rig()
        rig.remember(memory)
        val id = rig.newChat()
        rig.provider.script(MODEL_ID, reply("ok"))
        rig.send(id, "where do I keep the spare house key?")
        rig.finish(id, "ok")
        val sent = rig.sentText()
        assertTrue(sent, sent.contains("blue flower pot"))
    }

    /** The router answers "battery" from his phone with no model call: never for someone else. */
    @Test
    fun fastPathRouterNeverRunsForSomeoneElse() {
        val rig = rig(fastPath = true, names = listOf("get_battery_status"))
        val id = rig.boundChat(owner, otherPerson, room = true)
        // Held like an open chat screen, so a turn the router answered is still there to read.
        rig.drive { rig.service.addConversationReference(id) }
        rig.provider.script(MODEL_ID, reply("I can't check that here."))
        rig.othersMessage(id, "battery")
        val chat = rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.role == me.rerere.ai.core.MessageRole.ASSISTANT } }
        rig.awaitIdle(id, timeoutMs = 10_000)
        assertTrue("the router never read his battery: $ran", ran.isEmpty())
        assertEquals("I can't check that here.", rig.service.getConversationFlow(id).value.currentMessages.last().toText())
        rig.drive { rig.service.removeConversationReference(id) }
        assertTrue(chat.currentMessages.isNotEmpty())
    }

    @Test
    fun hisOwnBotChatKeepsTheFullList() {
        val rig = rig()
        val id = rig.boundChat(owner)
        OwnerDirectChats.mark(id)
        rig.provider.script(MODEL_ID, reply("ok"))
        rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("hi")), ownerTyped = true, notPresent = false)
        rig.finish(id, "ok")
        assertEquals(fullList, rig.toolsSeen())
    }

    @Test
    fun theAppKeepsTheFullList() {
        val rig = rig()
        val id = rig.newChat()
        rig.provider.script(MODEL_ID, reply("ok"))
        rig.send(id, "hi")
        rig.finish(id, "ok")
        assertEquals(fullList, rig.toolsSeen())
    }

    /** The app's own turn (a standup) in his room bridged to nobody: not someone else. */
    @Test
    fun appWrittenTurnInHisOwnRoomKeepsTheFullList() {
        val rig = rig()
        val id = rig.boundChat(room = true)
        rig.provider.script(MODEL_ID, reply("ok"))
        rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("standup")), appOrigin = me.rerere.rikkahub.room.RoomDaily.STANDUP_ORIGIN)
        rig.finish(id, "ok")
        assertEquals(fullList, rig.toolsSeen())
    }

    /** Termux "Continue" in his own bot chat: an app-written turn there, not someone else. */
    @Test
    fun termuxContinueInHisChatKeepsTheFullList() {
        val rig = rig()
        val id = rig.boundChat(owner)
        OwnerDirectChats.mark(id)
        rig.provider.script(MODEL_ID, reply("ok"))
        rig.drive { rig.service.sendMessage(id, listOf(UIMessagePart.Text("The job finished.")), appOrigin = AppOrigin.TERMUX, ownerTyped = true) }
        rig.finish(id, "ok")
        assertEquals(fullList, rig.toolsSeen())
    }
}

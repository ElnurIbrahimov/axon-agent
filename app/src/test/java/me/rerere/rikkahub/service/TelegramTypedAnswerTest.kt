package me.rerere.rikkahub.service

import android.app.Application
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.TelegramOwnerChat
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.TelegramChatRepository
import me.rerere.rikkahub.data.telegram.TelegramBotClient
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import me.rerere.rikkahub.data.telegram.TelegramCallbackQuery
import me.rerere.rikkahub.data.telegram.TelegramIncomingMessage
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Step
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * The agent asks a question with buttons and he types the answer instead of tapping. His message
 * deleted the question, then waited ten minutes behind the turn that still waited for the answer:
 * the chat looked dead until /stop. What he types is the answer now (his decision, 2026-12-22), and
 * a question that is no longer open swallows nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TelegramTypedAnswerTest {

    private val rigs = mutableListOf<ChatEngineRig>()
    private val services = mutableListOf<ServiceController<TelegramBotService>>()
    private val owner = 7301L
    private val cfg = TelegramBotConfig(defaultChatId = owner, whitelist = setOf(owner))
    private val ownerLookup = TelegramOwnerChat.lookup

    /** The chat's message numbers: his messages and the bot's share one row of them, as in Telegram. */
    private val messageIds = AtomicLong(100)

    @After
    fun tearDown() {
        TelegramOwnerChat.lookup = ownerLookup
        services.forEach { runCatching { it.destroy() } }
        rigs.lastOrNull()?.let { me.rerere.rikkahub.testsupport.TestWorkManager.shutdown(it.app) }
        rigs.asReversed().forEach { it.close() }
        sharedInboxRootOverride?.deleteRecursively()
        sharedInboxRootOverride = null
    }

    private val ask = Tool(
        name = "ask_user",
        description = "test tool",
        needsApproval = { true },
        execute = { listOf(UIMessagePart.Text("{}")) },
    )

    private fun rig(database: AppDatabase? = null) = ChatEngineRig(listOf(ask), database = database).also { rigs += it }

    private fun ChatEngineRig.bot(telegram: FakeTelegram): TelegramBotService {
        koin.loadModules(
            listOf(
                module {
                    single {
                        TelegramBotClient(
                            tokenProvider = { "0:test" },
                            // A closed local port: nothing the interceptor does not answer leaves the test.
                            proxyConfigProvider = { TelegramBotConfig(proxyEnabled = true, proxyType = "HTTP", proxyHost = "127.0.0.1", proxyPort = 9) },
                            interceptor = telegram,
                        )
                    }
                },
            ),
            allowOverride = true,
        )
        TelegramOwnerChat.lookup = { owner }
        return Robolectric.buildService(TelegramBotService::class.java).also { services += it }.get()
    }

    private fun telegram() = FakeTelegram(messageIds)

    /** Every Bot API call, recorded and answered in place. */
    private class FakeTelegram(private val messageIds: AtomicLong) : Interceptor {
        val calls = CopyOnWriteArrayList<Pair<String, String>>()

        /** An edit of one of the bot's messages hangs until this opens (a slow network). */
        @Volatile var slowEdits: CountDownLatch? = null

        /** How many sends holding [undeliverable] are still refused, as on a network error or a flood wait. */
        val refusals = AtomicInteger()
        @Volatile var undeliverable = "nothing"

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val method = request.url.encodedPath.substringAfterLast('/')
            val sent = request.body?.let { body -> Buffer().also { body.writeTo(it) }.readUtf8() }.orEmpty()
            if (method == "sendMessage" && undeliverable in sent && refusals.getAndUpdate { maxOf(0, it - 1) } > 0) {
                calls += "refused" to sent
                return answer(request, 400, """{"ok":false,"error_code":400,"description":"Bad Request"}""")
            }
            // Numbered before the test can see the call, so what he sends next has a higher number.
            val body = if (method in ANSWERS_TRUE) """{"ok":true,"result":true}"""
            else """{"ok":true,"result":{"message_id":${messageIds.incrementAndGet()},"date":0,"chat":{"id":0,"type":"private"}}}"""
            calls += method to sent
            if (method == "editMessageText") slowEdits?.await(20, TimeUnit.SECONDS)
            return answer(request, 200, body)
        }

        private fun answer(request: Request, code: Int, body: String) = Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).code(code).message("x")
            .body(body.toResponseBody("application/json".toMediaType())).build()

        fun sent(): List<JsonObject> = calls.filter { it.first == "sendMessage" }.map { Json.parseToJsonElement(it.second).jsonObject }

        fun texts(): List<String> = sent().map { it["text"]!!.jsonPrimitive.content }

        /** The callback data under the button labelled [label], from the newest message that has it. */
        fun button(label: String): String? = sent().asReversed().firstNotNullOfOrNull { message ->
            message["reply_markup"]?.jsonObject?.get("inline_keyboard")?.jsonArray?.flatMap { it.jsonArray }
                ?.map { it.jsonObject }
                ?.firstOrNull { it["text"]!!.jsonPrimitive.content == label }
                ?.get("callback_data")?.jsonPrimitive?.content
        }

        /** The answers his button taps got. */
        fun tapAnswers(): List<String> = calls.filter { it.first == "answerCallbackQuery" }
            .map { Json.parseToJsonElement(it.second).jsonObject["text"]?.jsonPrimitive?.content.orEmpty() }

        /** Whether message [id] got the "received, waiting" reaction. */
        fun queued(id: Long): Boolean = calls.any { (method, body) ->
            method == "setMessageReaction" && Json.parseToJsonElement(body).jsonObject["message_id"]?.jsonPrimitive?.longOrNull == id
        }

        private companion object {
            val ANSWERS_TRUE = setOf("answerCallbackQuery", "sendChatAction", "setMyCommands", "deleteMyCommands", "setMessageReaction", "deleteMessage")
        }
    }

    private fun update(id: Long, body: String): JsonObject = Json.parseToJsonElement(
        """{"update_id":$id,"message":{"message_id":$id,"date":0,"chat":{"id":$owner,"type":"private"},""" +
            """"from":{"id":$owner,"first_name":"Member"},$body}}""",
    ).jsonObject

    /** A message he sends now: numbered after everything in the chat so far. */
    private fun text(text: String, id: Long = messageIds.incrementAndGet()) = update(id, """"text":"$text"""")

    private fun photo(caption: String? = null, id: Long = messageIds.incrementAndGet()) = update(
        id,
        """"photo":[{"file_id":"p$id","width":800,"height":800}]""" + (caption?.let { ""","caption":"$it"""" } ?: ""),
    )

    private fun question(id: String, text: String, vararg options: String) =
        """{"id":"$id","question":"$text"""" + (if (options.isEmpty()) "" else ""","options":[${options.joinToString(",") { "\"$it\"" }}]""") + "}"

    private fun askCall(callId: String, vararg questions: String) = toolCall(callId, "ask_user", """{"questions":[${questions.joinToString(",")}]}""")

    private val whichOne = question("pick", "Which one?", "Red", "Green")

    private fun ChatEngineRig.conversationId(): Uuid = awaitValue(30_000, { "the chat never got a conversation" }) {
        drive { koin.get<TelegramChatRepository>().getByChatId(owner) }?.conversationId?.let { Uuid.parse(it) }
    }

    private fun ChatEngineRig.awaitQuestion(telegram: FakeTelegram, containing: String, times: Int = 1) =
        awaitValue(30_000, { "the question \"$containing\" was never asked: ${telegram.texts()}" }) {
            telegram.texts().filter { it.contains(containing) }.takeIf { it.size >= times }
        }

    /** A crew of his with only its host, saved, so /room lists it. */
    private fun ChatEngineRig.crew(): Uuid = newChat().also { id ->
        drive {
            service.updateConversationState(id) { c -> c.copy(roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId) }
            service.persistLiveState(id)
            if (repo.getConversationById(id) == null) repo.insertConversation(service.getConversationFlow(id).value)
        }
    }

    private fun ChatEngineRig.command(bot: TelegramBotService, text: String) = drive(timeoutMs = 30_000) {
        val id = messageIds.incrementAndGet()
        bot.handleBuiltInCommand(cfg, TelegramIncomingMessage(updateId = id, messageId = id, chatId = owner, senderId = owner, text = text))
    }

    private fun Conversation.call(id: String) = currentMessages.flatMap { it.getTools() }.first { it.toolCallId == id }

    private fun Conversation.users() = currentMessages.filter { it.role == MessageRole.USER }.map { it.toText() }

    private fun ChatEngineRig.awaitReply(id: Uuid, text: String) =
        awaitState(id, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText().endsWith(text) } }

    @Test
    fun `a typed answer to a question with buttons goes to the waiting turn`() {
        val rig = rig()
        val telegram = telegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, askCall("ask-1", whichOne), reply("Blue it is."))
        bot.dispatchUpdates(cfg, listOf(text("buy the shirt")))
        val asked = rig.awaitQuestion(telegram, "Which one?").single()
        assertTrue(asked, asked.contains("(or type your answer)"))
        val red = telegram.button("Red")!!

        val answer = messageIds.incrementAndGet()
        bot.dispatchUpdates(cfg, listOf(text("the blue one", id = answer)))

        val id = rig.conversationId()
        val done = rig.awaitReply(id, "Blue it is.")
        assertEquals(ToolApprovalState.Answered("""{"answers":{"pick":"the blue one"}}"""), done.call("ask-1").approvalState)
        assertEquals("the answer is no message of its own", listOf("buy the shirt"), done.users())
        rig.awaitIdle(id, timeoutMs = 30_000)
        assertFalse("and it never waited in a queue", telegram.queued(answer))
        assertEquals("the turn went on once", 2, rig.provider.requests.count { it.streamed })
        // The answer reaches Telegram, and the old buttons say what happened to them.
        rig.awaitValue(30_000, { "the reply never reached Telegram" }) { telegram.calls.firstOrNull { it.second.contains("Blue it is.") } }
        rig.drive { bot.handleCallbackQuery(cfg, TelegramCallbackQuery(1, "tap", owner, 101, owner, red)) }
        assertEquals(listOf(APPROVAL_ALREADY_HANDLED), telegram.tapAnswers())
    }

    @Test
    fun `a card of two questions takes two typed answers in order`() {
        val rig = rig()
        val telegram = telegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, askCall("ask-1", whichOne, question("size", "What size?")), reply("Ordered."))
        bot.dispatchUpdates(cfg, listOf(text("buy the shirt")))
        rig.awaitQuestion(telegram, "Which one?")

        bot.dispatchUpdates(cfg, listOf(text("the blue one")))
        rig.awaitQuestion(telegram, "What size?")
        bot.dispatchUpdates(cfg, listOf(text("large")))

        val done = rig.awaitReply(rig.conversationId(), "Ordered.")
        assertEquals(ToolApprovalState.Answered("""{"answers":{"pick":"the blue one","size":"large"}}"""), done.call("ask-1").approvalState)
        assertEquals(listOf("buy the shirt"), done.users())
    }

    @Test
    fun `a second message while the answered turn goes on is a turn of its own and stops nothing`() {
        val rig = rig()
        val telegram = telegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, askCall("ask-1", whichOne), reply("Blue it is.", pauseAfterChunk = 1), reply("You are welcome."))
        bot.dispatchUpdates(cfg, listOf(text("buy the shirt")))
        rig.awaitQuestion(telegram, "Which one?")
        bot.dispatchUpdates(cfg, listOf(text("the blue one")))
        // The answer is in and its turn writes the reply.
        rig.awaitGate(rig.provider.gate(MODEL_ID, 2), timeoutMs = 30_000)

        val second = messageIds.incrementAndGet()
        bot.dispatchUpdates(cfg, listOf(text("and thanks", id = second)))
        rig.awaitValue(30_000, { "the second message never queued" }) { true.takeIf { telegram.queued(second) } }
        rig.provider.gate(MODEL_ID, 2).release()

        val done = rig.awaitReply(rig.conversationId(), "You are welcome.")
        assertEquals(ToolApprovalState.Answered("""{"answers":{"pick":"the blue one"}}"""), done.call("ask-1").approvalState)
        assertEquals(listOf("buy the shirt", "and thanks"), done.users())
        assertTrue(done.currentMessages.map { it.toText() }.toString(), done.currentMessages.any { it.toText().endsWith("Blue it is.") })
        assertTrue(telegram.texts().toString(), telegram.texts().none { it == TelegramBotService.QUEUED_NOT_PROCESSED })
    }

    /**
     * On a card of two questions, [first] answers "Which one?" and, before "What size?" has reached
     * him, he sends "it is for my brother". That is no size: it waits its turn as a message.
     */
    private fun secondMessageBehind(expectedFirst: String, first: (ChatEngineRig, TelegramBotService, FakeTelegram) -> Unit) {
        val rig = rig()
        val telegram = telegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, askCall("ask-1", whichOne, question("size", "What size?")), reply("Ordered."), reply("Nice of you."))
        bot.dispatchUpdates(cfg, listOf(text("buy the shirt")))
        rig.awaitQuestion(telegram, "Which one?")
        // Showing the first answer takes a while: the second question is not out yet.
        val slow = CountDownLatch(1).also { telegram.slowEdits = it }
        first(rig, bot, telegram)
        rig.awaitValue(30_000, { "the first answer was never taken" }) {
            telegram.calls.firstOrNull { it.first == "editMessageText" && "→" in it.second && expectedFirst in it.second }
        }
        val behind = messageIds.incrementAndGet()
        bot.dispatchUpdates(cfg, listOf(text("it is for my brother", id = behind)))
        slow.countDown()

        rig.awaitQuestion(telegram, "What size?")
        rig.awaitValue(30_000, { "the message behind the answer never queued" }) { true.takeIf { telegram.queued(behind) } }
        val id = rig.conversationId()
        assertTrue("the second question still waits", rig.drive { rig.service.isToolApprovalPending(id, "ask-1") })
        bot.dispatchUpdates(cfg, listOf(text("large")))

        val done = rig.awaitReply(id, "Nice of you.")
        assertEquals(ToolApprovalState.Answered("""{"answers":{"pick":"$expectedFirst","size":"large"}}"""), done.call("ask-1").approvalState)
        assertEquals(listOf("buy the shirt", "it is for my brother"), done.users())
    }

    @Test
    fun `a message right behind an answer never answers the next question, which he has not seen`() =
        secondMessageBehind("the blue one") { _, bot, _ -> bot.dispatchUpdates(cfg, listOf(text("the blue one"))) }

    @Test
    fun `a message right behind a tap never answers the next question either`() =
        secondMessageBehind("Red") { rig, bot, telegram ->
            val red = telegram.button("Red")!!
            // On its own: the tap's handler returns only once the slow edit has.
            rig.scope.launch { bot.handleCallbackQuery(cfg, TelegramCallbackQuery(1, "tap", owner, 101, owner, red)) }
        }

    @Test
    fun `a message sent before the question is no answer to it`() {
        val rig = rig()
        val telegram = telegram()
        val bot = rig.bot(telegram)
        val call = Step.Reply(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Tool(toolCallId = "ask-1", toolName = "ask_user", input = """{"questions":[$whichOne]}"""))),
            pauseAfterChunk = 0,
        )
        rig.provider.script(MODEL_ID, call, reply("Blue it is."), reply("Two receipts."))
        bot.dispatchUpdates(cfg, listOf(text("buy the shirt")))
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 30_000)
        // He sends it while the agent works; the bot holds it (the rest of an album) until the question is out.
        val early = messageIds.incrementAndGet()
        rig.provider.gate(MODEL_ID, 1).release()
        rig.awaitQuestion(telegram, "Which one?")
        val id = rig.conversationId()

        bot.dispatchUpdates(cfg, listOf(text("add these up", id = early)))
        rig.awaitValue(30_000, { "the earlier message never queued" }) { true.takeIf { telegram.queued(early) } }
        assertTrue("the question still waits", rig.drive { rig.service.isToolApprovalPending(id, "ask-1") })
        bot.dispatchUpdates(cfg, listOf(text("the blue one")))

        val done = rig.awaitReply(id, "Two receipts.")
        assertEquals(ToolApprovalState.Answered("""{"answers":{"pick":"the blue one"}}"""), done.call("ask-1").approvalState)
        assertEquals(listOf("buy the shirt", "add these up"), done.users())
    }

    @Test
    fun `a question that never reached him is asked again before anything answers it`() {
        val rig = rig()
        val telegram = telegram()
        val bot = rig.bot(telegram)
        telegram.undeliverable = "Which one?"
        telegram.refusals.set(1)
        rig.provider.script(MODEL_ID, askCall("ask-1", whichOne), reply("Blue it is."))
        bot.dispatchUpdates(cfg, listOf(text("buy the shirt")))
        rig.awaitValue(30_000, { "the question was never tried" }) { telegram.calls.firstOrNull { it.first == "refused" } }
        val id = rig.conversationId()

        bot.dispatchUpdates(cfg, listOf(text("are you there?")))
        rig.awaitQuestion(telegram, "Which one?")
        rig.awaitQuestion(telegram, TelegramBotService.QUESTION_STILL_OPEN)
        assertTrue("nothing answered it", rig.drive { rig.service.isToolApprovalPending(id, "ask-1") })
        bot.dispatchUpdates(cfg, listOf(text("the blue one")))

        val done = rig.awaitReply(id, "Blue it is.")
        assertEquals(ToolApprovalState.Answered("""{"answers":{"pick":"the blue one"}}"""), done.call("ask-1").approvalState)
        assertEquals(listOf("buy the shirt"), done.users())
    }

    @Test
    fun `a photo without words is no answer, and the question stays`() {
        val rig = rig()
        val telegram = telegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, askCall("ask-1", whichOne), reply("Blue it is."))
        bot.dispatchUpdates(cfg, listOf(text("buy the shirt")))
        rig.awaitQuestion(telegram, "Which one?")
        val id = rig.conversationId()

        bot.dispatchUpdates(cfg, listOf(photo()))
        rig.awaitQuestion(telegram, TelegramBotService.ANSWER_FIRST)
        assertTrue("still waiting", rig.drive { rig.service.isToolApprovalPending(id, "ask-1") })
        assertEquals(1, rig.provider.requests.count { it.streamed })

        // Words with a photo are the answer; he is told the photo was not used.
        bot.dispatchUpdates(cfg, listOf(photo(caption = "the blue one")))
        val done = rig.awaitReply(id, "Blue it is.")
        assertEquals(ToolApprovalState.Answered("""{"answers":{"pick":"the blue one"}}"""), done.call("ask-1").approvalState)
        rig.awaitQuestion(telegram, TelegramBotService.ANSWER_TEXT_ONLY)
    }

    @Test
    fun `a question already answered in the app does not swallow his next message`() {
        val rig = rig()
        val telegram = telegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, askCall("ask-1", whichOne), reply("Red it is."), reply("Booked."))
        bot.dispatchUpdates(cfg, listOf(text("buy the shirt")))
        rig.awaitQuestion(telegram, "Which one?")
        val id = rig.conversationId()
        val fromTheApp = """{"answers":{"pick":"Red"}}"""
        assertTrue(rig.drive { rig.service.answerToolApproval(id, "ask-1", approved = true, answer = fromTheApp) })
        rig.awaitReply(id, "Red it is.")
        rig.awaitIdle(id, timeoutMs = 30_000)

        bot.dispatchUpdates(cfg, listOf(text("book the hotel")))

        val done = rig.awaitReply(id, "Booked.")
        assertEquals(listOf("buy the shirt", "book the hotel"), done.users())
        assertEquals(ToolApprovalState.Answered(fromTheApp), done.call("ask-1").approvalState)
    }

    @Test
    fun `stop still drops the question, and the next message is a new request`() {
        val rig = rig()
        val telegram = telegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, askCall("ask-1", whichOne), reply("Booked."))
        bot.dispatchUpdates(cfg, listOf(text("buy the shirt")))
        rig.awaitQuestion(telegram, "Which one?")
        val id = rig.conversationId()

        rig.drive(timeoutMs = 30_000) { bot.handleStopCommand(owner) }
        assertFalse(rig.drive { rig.service.isToolApprovalPending(id, "ask-1") })
        bot.dispatchUpdates(cfg, listOf(text("book the hotel")))

        val done = rig.awaitReply(id, "Booked.")
        assertEquals(listOf("buy the shirt", "book the hotel"), done.users())
    }

    @Test
    fun `with two questions open the text answers the one he tapped Other on`() {
        val rig = rig()
        val telegram = telegram()
        val bot = rig.bot(telegram)
        fun part(id: String, text: String, option: String) =
            UIMessagePart.Tool(toolCallId = id, toolName = "ask_user", input = """{"questions":[${question("q", text, option)}]}""")
        rig.provider.script(
            MODEL_ID,
            Step.Reply(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(part("ask-a", "Which one?", "Red"), part("ask-b", "What size?", "Small")))),
            reply("Ordered."),
        )
        bot.dispatchUpdates(cfg, listOf(text("buy the shirt")))
        rig.awaitQuestion(telegram, "Which one?")
        rig.awaitQuestion(telegram, "What size?")
        val id = rig.conversationId()
        val other = telegram.button("Small")!!.replaceFirst(Regex("^clr:0:0:"), "clr:0:o:")
        rig.drive { bot.handleCallbackQuery(cfg, TelegramCallbackQuery(1, "tap", owner, 101, owner, other)) }

        bot.dispatchUpdates(cfg, listOf(text("large")))
        rig.awaitState(id, timeoutMs = 30_000) { it.call("ask-b").approvalState is ToolApprovalState.Answered }
        assertTrue("the first one still waits", rig.drive { rig.service.isToolApprovalPending(id, "ask-a") })
        bot.dispatchUpdates(cfg, listOf(text("the blue one")))

        val done = rig.awaitReply(id, "Ordered.")
        assertEquals(ToolApprovalState.Answered("""{"answers":{"q":"large"}}"""), done.call("ask-b").approvalState)
        assertEquals(ToolApprovalState.Answered("""{"answers":{"q":"the blue one"}}"""), done.call("ask-a").approvalState)
    }

    @Test
    fun `after a restart the open question is asked again instead of his message waiting behind it`() {
        val before = rig()
        val telegramBefore = telegram()
        val botBefore = before.bot(telegramBefore)
        before.provider.script(MODEL_ID, askCall("ask-1", whichOne))
        botBefore.dispatchUpdates(cfg, listOf(text("buy the shirt")))
        before.awaitQuestion(telegramBefore, "Which one?")
        val id = before.conversationId()
        before.awaitIdle(id, timeoutMs = 30_000)
        assertTrue("saved waiting", before.persisted(id)!!.call("ask-1").isPending)
        services.forEach { it.destroy() }
        services.clear()
        val database = before.endProcess()

        val after = rig(database)
        val telegram = telegram()
        val bot = after.bot(telegram)
        after.provider.script(MODEL_ID, reply("Blue it is."))
        bot.dispatchUpdates(cfg, listOf(text("the blue one")))
        after.awaitQuestion(telegram, TelegramBotService.QUESTION_STILL_OPEN)
        after.awaitQuestion(telegram, "Which one?")
        bot.dispatchUpdates(cfg, listOf(text("the blue one")))

        val done = after.awaitReply(id, "Blue it is.")
        assertEquals(ToolApprovalState.Answered("""{"answers":{"pick":"the blue one"}}"""), done.call("ask-1").approvalState)
        assertEquals(listOf("buy the shirt"), done.users())
    }

    @Test
    fun `in a chat bound to a crew the typed answer goes to the member who asked`() {
        val rig = rig()
        val telegram = telegram()
        val bot = rig.bot(telegram)
        val id = rig.crew()
        rig.drive {
            rig.koin.get<TelegramChatRepository>()
                .upsert(TelegramChatEntity(chatId = owner, conversationId = id.toString(), createdAtMs = 0, lastMessageAtMs = 0))
        }
        rig.provider.script(MODEL_ID, askCall("ask-1", whichOne), reply("Blue it is."))
        bot.dispatchUpdates(cfg, listOf(text("buy the shirt")))
        rig.awaitQuestion(telegram, "Which one?")

        bot.dispatchUpdates(cfg, listOf(text("the blue one")))

        val done = rig.awaitReply(id, "Blue it is.")
        assertEquals(ToolApprovalState.Answered("""{"answers":{"pick":"the blue one"}}"""), done.call("ask-1").approvalState)
        assertEquals(listOf("buy the shirt"), done.users())
    }

    @Test
    fun `room ends the turn that waits in the chat he leaves, and his next message goes to the crew`() {
        val rig = rig()
        val telegram = telegram()
        val bot = rig.bot(telegram)
        val crew = rig.crew()
        rig.provider.script(MODEL_ID, askCall("ask-1", whichOne), reply("Launch planned."))
        bot.dispatchUpdates(cfg, listOf(text("buy the shirt")))
        rig.awaitQuestion(telegram, "Which one?")
        val old = rig.conversationId()

        rig.command(bot, "/room 1")
        rig.awaitQuestion(telegram, "is cancelled")
        assertFalse("the old question is over", rig.drive { rig.service.isToolApprovalPending(old, "ask-1") })
        bot.dispatchUpdates(cfg, listOf(text("plan the launch")))

        val done = rig.awaitReply(crew, "Launch planned.")
        assertEquals(listOf("plan the launch"), done.users())
        val left = rig.persisted(old)!!
        assertFalse("nobody answered it for him", left.call("ask-1").approvalState is ToolApprovalState.Answered)
        assertEquals(listOf("buy the shirt"), left.users())
    }

    /**
     * The phone had no network: with a question open he sent [command] and then a request, and both come
     * in at once. They run side by side, so the request must not become the answer to the question
     * the command is ending. Returns the rig and the chat the question was in.
     */
    private fun commandAndRequestTogether(command: String): Pair<ChatEngineRig, Uuid> {
        val rig = rig()
        val telegram = telegram()
        val bot = rig.bot(telegram)
        rig.crew()
        rig.provider.script(MODEL_ID, askCall("ask-1", whichOne), reply("Launch planned."))
        bot.dispatchUpdates(cfg, listOf(text("buy the shirt")))
        rig.awaitQuestion(telegram, "Which one?")
        val old = rig.conversationId()

        bot.dispatchUpdates(cfg, listOf(text(command), text("plan the launch")))
        // The command needs the database, which waits for this thread: the request gets there first.
        Thread.sleep(300)

        rig.awaitValue(30_000, { "the request got no answer: ${telegram.texts()}" }) { telegram.calls.firstOrNull { "Launch planned." in it.second } }
        assertFalse("nobody answered the question for him", rig.persisted(old)!!.call("ask-1").approvalState is ToolApprovalState.Answered)
        assertFalse(rig.drive { rig.service.isToolApprovalPending(old, "ask-1") })
        assertTrue(telegram.texts().toString(), telegram.texts().none { it == TelegramBotService.QUEUED_NOT_PROCESSED })
        return rig to old
    }

    @Test
    fun `a request that comes in together with the stop before it is a request`() {
        val (rig, old) = commandAndRequestTogether("/stop")
        assertEquals(listOf("buy the shirt", "plan the launch"), rig.persisted(old)!!.users())
    }

    @Test
    fun `a request that comes in together with the new before it starts the fresh chat`() {
        val (rig, old) = commandAndRequestTogether("/new")
        assertEquals(listOf("buy the shirt"), rig.persisted(old)!!.users())
        assertEquals(listOf("plan the launch"), rig.persisted(rig.conversationId())!!.users())
    }

    @Test
    fun `a request that comes in together with the room before it goes to the crew`() {
        val (rig, old) = commandAndRequestTogether("/room 1")
        assertEquals(listOf("buy the shirt"), rig.persisted(old)!!.users())
        val crew = rig.persisted(rig.conversationId())!!
        assertTrue(crew.roomMode.isRoom)
        assertEquals(listOf("plan the launch"), crew.users())
    }

    /** He sent "it is for my brother" and then [command], while the message still waited behind the answer before it. */
    private fun commandAfterAWaitingMessage(command: String) {
        val rig = rig()
        val telegram = telegram()
        val bot = rig.bot(telegram)
        val checks = AtomicInteger()
        bot.inboundRateLimiter = InboundRateLimiter(now = { checks.incrementAndGet(); 0L })
        rig.crew()
        rig.provider.script(MODEL_ID, askCall("ask-1", whichOne, question("size", "What size?")), reply("Too much."))
        bot.dispatchUpdates(cfg, listOf(text("buy the shirt")))
        rig.awaitQuestion(telegram, "Which one?")
        val old = rig.conversationId()
        val slow = CountDownLatch(1).also { telegram.slowEdits = it }
        bot.dispatchUpdates(cfg, listOf(text("the blue one")))
        rig.awaitValue(30_000, { "the first answer was never taken" }) { telegram.calls.firstOrNull { it.first == "editMessageText" && "→" in it.second } }

        val waiting = messageIds.incrementAndGet()
        bot.dispatchUpdates(cfg, listOf(text("it is for my brother", id = waiting)))
        // Past the bot's front door; from there to the question's lock it is one step.
        rig.awaitValue(30_000, { "the message never came in" }) { true.takeIf { checks.get() == 3 } }
        Thread.sleep(200)
        bot.dispatchUpdates(cfg, listOf(text(command)))
        rig.awaitValue(30_000, { "the command did nothing" }) { true.takeIf { !rig.drive { rig.service.isToolApprovalPending(old, "ask-1") } } }
        slow.countDown()

        rig.awaitValue(30_000, { "he was not told: ${telegram.texts()}" }) {
            telegram.sent().firstOrNull {
                it["text"]!!.jsonPrimitive.content == TelegramBotService.QUEUED_NOT_PROCESSED &&
                    it["reply_parameters"]?.jsonObject?.get("message_id")?.jsonPrimitive?.longOrNull == waiting
            }
        }
        rig.awaitIdle(old, timeoutMs = 30_000)
        assertEquals(listOf("buy the shirt"), rig.persisted(old)!!.users())
        assertEquals("it started no turn anywhere", 1, rig.provider.requests.count { it.streamed })
    }

    @Test
    fun `a message still waiting when a stop comes is not started after it, and he is told`() = commandAfterAWaitingMessage("/stop")

    @Test
    fun `a message still waiting when a room comes does not go to the crew, and he is told`() = commandAfterAWaitingMessage("/room 1")

    @Test
    fun `a room that leads nowhere leaves the open question as it was`() {
        val rig = rig()
        val telegram = telegram()
        val bot = rig.bot(telegram)
        rig.crew()
        rig.provider.script(MODEL_ID, askCall("ask-1", whichOne), reply("Blue it is."))
        bot.dispatchUpdates(cfg, listOf(text("buy the shirt")))
        rig.awaitQuestion(telegram, "Which one?")

        bot.dispatchUpdates(cfg, listOf(text("/room nowhere")))
        rig.awaitQuestion(telegram, "No room matches")
        bot.dispatchUpdates(cfg, listOf(text("the blue one")))

        val done = rig.awaitReply(rig.conversationId(), "Blue it is.")
        assertEquals(ToolApprovalState.Answered("""{"answers":{"pick":"the blue one"}}"""), done.call("ask-1").approvalState)
    }

    @Test
    fun `a stop over the rate limit leaves the open question as it was`() {
        val rig = rig()
        val telegram = telegram()
        val bot = rig.bot(telegram)
        val clock = AtomicLong()
        bot.inboundRateLimiter = InboundRateLimiter(maxPerWindow = 1, windowMs = 1_000, now = clock::get)
        rig.provider.script(MODEL_ID, askCall("ask-1", whichOne), reply("Blue it is."))
        bot.dispatchUpdates(cfg, listOf(text("buy the shirt")))
        rig.awaitQuestion(telegram, "Which one?")

        bot.dispatchUpdates(cfg, listOf(text("/stop")))
        rig.awaitQuestion(telegram, "Slow down a little")
        clock.set(1_000)
        bot.dispatchUpdates(cfg, listOf(text("the blue one")))

        val done = rig.awaitReply(rig.conversationId(), "Blue it is.")
        assertEquals(ToolApprovalState.Answered("""{"answers":{"pick":"the blue one"}}"""), done.call("ask-1").approvalState)
    }

    @Test
    fun `a turn that asks after he moved to a crew leaves its question in the app`() {
        val rig = rig()
        val telegram = telegram()
        val bot = rig.bot(telegram)
        val crew = rig.crew()
        val call = Step.Reply(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Tool(toolCallId = "ask-1", toolName = "ask_user", input = """{"questions":[$whichOne]}"""))),
            pauseAfterChunk = 0,
        )
        rig.provider.script(MODEL_ID, call, reply("Launch planned."))
        bot.dispatchUpdates(cfg, listOf(text("buy the shirt")))
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 30_000)
        val old = rig.conversationId()
        rig.command(bot, "/room 1")
        bot.dispatchUpdates(cfg, listOf(text("plan the launch")))

        rig.provider.gate(MODEL_ID, 1).release()

        val done = rig.awaitReply(crew, "Launch planned.")
        assertEquals(listOf("plan the launch"), done.users())
        rig.awaitQuestion(telegram, TelegramBotService.QUESTION_IN_THE_APP)
        assertTrue("not asked here: ${telegram.texts()}", telegram.texts().none { "Which one?" in it })
        assertTrue("it waits in the app", rig.drive { rig.service.isToolApprovalPending(old, "ask-1") })
    }

    @Test
    fun `a question from before the bot was removed does not swallow his first message back`() {
        val rig = rig()
        val telegram = telegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, askCall("ask-1", whichOne), reply("Hello again."))
        bot.dispatchUpdates(cfg, listOf(text("buy the shirt")))
        rig.awaitQuestion(telegram, "Which one?")
        val old = rig.conversationId()
        val removed = """{"update_id":2,"my_chat_member":{"chat":{"id":$owner,"type":"private"},"new_chat_member":{"status":"kicked"}}}"""
        bot.dispatchUpdates(cfg, listOf(Json.parseToJsonElement(removed).jsonObject))
        rig.awaitValue(30_000, { "the chat was never unbound" }) {
            true.takeIf { rig.drive { rig.koin.get<TelegramChatRepository>().getByChatId(owner) } == null }
        }

        bot.dispatchUpdates(cfg, listOf(text("hello")))

        val fresh = rig.awaitValue(30_000, { "no new conversation" }) {
            rig.drive { rig.koin.get<TelegramChatRepository>().getByChatId(owner) }?.conversationId?.let { Uuid.parse(it) }?.takeIf { it != old }
        }
        rig.awaitReply(fresh, "Hello again.")
        assertTrue("the question still waits in the app", rig.drive { rig.service.isToolApprovalPending(old, "ask-1") })
    }
}

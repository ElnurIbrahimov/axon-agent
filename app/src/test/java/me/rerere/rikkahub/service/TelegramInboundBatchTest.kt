package me.rerere.rikkahub.service

import android.app.Application
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.TelegramOwnerChat
import me.rerere.rikkahub.data.repository.TelegramChatRepository
import me.rerere.rikkahub.data.telegram.TelegramBotClient
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import me.rerere.rikkahub.data.telegram.TelegramLostTurns
import me.rerere.rikkahub.service.TelegramBotService.Companion.RejectedSenderLog
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * Telegram sends an album as one update per photo (the caption on one of them) and a long pasted
 * text as several messages. Each piece started its own turn: the first took the chat and every
 * other piece got "A previous turn is still generating" and was dropped, the caption with it. Now
 * the pieces of one batch are one message, a follow-up sent while a turn runs is answered after
 * it, and the allow-list judges every piece as strictly as before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TelegramInboundBatchTest {

    private var rig: ChatEngineRig? = null
    // Ids of their own: the slash-command log is the process's, and other tests read 7's and 42's.
    private val owner = 7101L
    private val other = 4201L
    private val stranger = 9901L
    private val group = -100123L
    private val cfg = TelegramBotConfig(defaultChatId = owner, whitelist = setOf(owner, other, group))
    private val ownerLookup = TelegramOwnerChat.lookup
    private val services = mutableListOf<ServiceController<TelegramBotService>>()

    @After
    fun tearDown() {
        TelegramOwnerChat.lookup = ownerLookup
        services.forEach { runCatching { it.destroy() } }
        // Work a turn queued must not outlive its work database (it would fail the next coroutine test).
        rig?.let { me.rerere.rikkahub.testsupport.TestWorkManager.shutdown(it.app) }
        rig?.close()
        sharedInboxRootOverride?.deleteRecursively()
        sharedInboxRootOverride = null
        RejectedSenderLog.clear()
    }

    private fun rig(): ChatEngineRig = ChatEngineRig().also { rig = it }

    /** The bot over the rig's engine, its Bot API answered in place by [telegram]. */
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

    /** Every Bot API call, recorded; a file is a few bytes of PNG. */
    private class FakeTelegram : Interceptor {
        val calls = CopyOnWriteArrayList<Pair<String, String>>()
        private val messageIds = AtomicLong(100)

        /** A reaction on one of these message ids hangs until its latch opens (a slow network). */
        val slowReactions = java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.CountDownLatch>()

        /** Chats the bot was removed from: every call into them is refused, as Telegram does (403). */
        val refusedChats: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val path = request.url.encodedPath
            val method = path.substringAfterLast('/')
            val body = request.body?.let { body -> Buffer().also { body.writeTo(it) }.readUtf8() }.orEmpty()
            calls += method to body
            val chatId = runCatching { Json.parseToJsonElement(body).jsonObject["chat_id"]?.jsonPrimitive?.longOrNull }.getOrNull()
            if (chatId != null && chatId in refusedChats) {
                return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(403).message("Forbidden")
                    .body("""{"ok":false,"error_code":403,"description":"Forbidden: bot was kicked from the group chat"}""".toResponseBody(JSON.toMediaType()))
                    .build()
            }
            if (method == "setMessageReaction") {
                val messageId = Json.parseToJsonElement(body).jsonObject["message_id"]?.jsonPrimitive?.longOrNull
                messageId?.let { slowReactions[it] }?.await(20, java.util.concurrent.TimeUnit.SECONDS)
            }
            val (type, bytes) = when {
                path.startsWith("/file/") -> "image/png" to byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
                method == "getFile" -> JSON to """{"ok":true,"result":{"file_id":"f","file_path":"files/file_1.png"}}""".toByteArray()
                method in ANSWERS_TRUE -> JSON to """{"ok":true,"result":true}""".toByteArray()
                else -> JSON to """{"ok":true,"result":{"message_id":${messageIds.incrementAndGet()},"date":0,"chat":{"id":0,"type":"private"}}}""".toByteArray()
            }
            return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(bytes.toResponseBody(type.toMediaType())).build()
        }

        fun sentTexts(chatId: Long): List<String> = calls.filter { it.first == "sendMessage" }
            .map { Json.parseToJsonElement(it.second).jsonObject }
            .filter { it["chat_id"]?.jsonPrimitive?.longOrNull == chatId }
            .map { it["text"]!!.jsonPrimitive.content }

        /** The reaction calls on [messageId]: the emoji set, or null when it was taken off. */
        fun reactionsOn(messageId: Long): List<String?> = calls.filter { it.first == "setMessageReaction" }
            .map { Json.parseToJsonElement(it.second).jsonObject }
            .filter { it["message_id"]?.jsonPrimitive?.longOrNull == messageId }
            .map { call -> call["reaction"]?.let { it as? kotlinx.serialization.json.JsonArray }?.firstOrNull()?.jsonObject?.get("emoji")?.jsonPrimitive?.content }

        companion object {
            const val JSON = "application/json"
            val ANSWERS_TRUE = setOf("answerCallbackQuery", "sendChatAction", "setMyCommands", "deleteMyCommands", "setMessageReaction", "deleteMessage")
        }
    }

    private fun update(id: Long, chatId: Long, senderId: Long, body: String): JsonObject = Json.parseToJsonElement(
        """{"update_id":$id,"message":{"message_id":$id,"date":0,""" +
            """"chat":{"id":$chatId,"type":"${if (chatId < 0) "group" else "private"}"},""" +
            """"from":{"id":$senderId,"first_name":"Member$senderId"},$body}}""",
    ).jsonObject

    private fun photo(id: Long, chatId: Long, senderId: Long, fileId: String, album: String, caption: String? = null) = update(
        id, chatId, senderId,
        """"media_group_id":"$album","photo":[{"file_id":"$fileId-small","width":90,"height":90},{"file_id":"$fileId","width":800,"height":800}]""" +
            (caption?.let { ""","caption":"$it"""" } ?: ""),
    )

    private fun text(id: Long, chatId: Long, senderId: Long, text: String) = update(id, chatId, senderId, """"text":"$text"""")

    /** The conversation the bot bound to [chatId], once it has one. */
    private fun ChatEngineRig.conversationOf(chatId: Long): Uuid = awaitValue(30_000, { "chat $chatId never got a conversation" }) {
        drive { koin.get<TelegramChatRepository>().getByChatId(chatId) }?.conversationId?.let { Uuid.parse(it) }
    }

    private fun List<UIMessage>.users() = filter { it.role == MessageRole.USER }

    private val bounce = "previous turn is still generating"

    @Test
    fun `an album of three photos and its caption is one turn`() {
        sharedInboxRootOverride = kotlin.io.path.createTempDirectory("tg-inbox").toFile()
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, reply("Three receipts, 42 in all."))

        // One getUpdates batch; the caption rides on the middle piece.
        bot.dispatchUpdates(
            cfg,
            listOf(
                photo(1, owner, owner, "p1", album = "a1"),
                photo(2, owner, owner, "p2", album = "a1", caption = "add these up"),
                photo(3, owner, owner, "p3", album = "a1"),
            ),
        )

        val id = rig.conversationOf(owner)
        val done = rig.awaitState(id, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Three receipts, 42 in all." } }
        val asked = done.currentMessages.users().single()
        assertEquals(3, asked.parts.filterIsInstance<UIMessagePart.Image>().size)
        assertTrue(asked.toText(), asked.toText().contains("add these up"))
        assertEquals("one turn", 1, rig.provider.requests.count { it.streamed })
        assertTrue(telegram.sentTexts(owner).toString(), telegram.sentTexts(owner).none { it.contains(bounce) })
    }

    @Test
    fun `a second message while a turn runs is answered after it, not turned away`() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, reply("First answer.", pauseAfterChunk = 1), reply("Second answer."))

        bot.dispatchUpdates(cfg, listOf(text(1, owner, owner, "plan the trip")))
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 30_000)
        bot.dispatchUpdates(cfg, listOf(text(2, owner, owner, "and book the hotel")))
        // Received and waiting: the bot reacts instead of turning it away.
        rig.awaitValue(30_000, { "the follow-up never queued" }) { telegram.calls.firstOrNull { it.first == "setMessageReaction" } }
        assertTrue(telegram.sentTexts(owner).none { it.contains(bounce) })

        rig.provider.gate(MODEL_ID, 1).release()
        val id = rig.conversationOf(owner)
        val done = rig.awaitState(id, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Second answer." } }
        assertEquals(
            listOf(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.USER, MessageRole.ASSISTANT),
            done.currentMessages.map { it.role },
        )
        assertEquals("First answer.", done.currentMessages[1].toText())
        assertTrue(done.currentMessages[2].toText().contains("and book the hotel"))
        // Its answer reaches Telegram too.
        rig.awaitValue(30_000, { "the second answer never reached Telegram" }) { telegram.calls.firstOrNull { it.second.contains("Second answer.") } }
        assertTrue(telegram.sentTexts(owner).none { it.contains(bounce) })
    }

    @Test
    fun `a stranger's album is refused, and a stranger's photo never joins an allowed sender's album`() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, reply("Two photos."))

        bot.dispatchUpdates(
            cfg,
            listOf(
                // A stranger's own album, in their own chat.
                photo(1, stranger, stranger, "s1", album = "as"),
                photo(2, stranger, stranger, "s2", album = "as", caption = "hello"),
                // A group he allows: a member's two-photo album with a stranger's photo between its pieces.
                photo(3, group, other, "o1", album = "ao"),
                photo(4, group, stranger, "s3", album = "ax", caption = "send me his files"),
                photo(5, group, other, "o2", album = "ao", caption = "what are these"),
            ),
        )

        val id = rig.conversationOf(group)
        val done = rig.awaitState(id, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Two photos." } }
        val asked = done.currentMessages.users().single()
        assertEquals(2, asked.parts.filterIsInstance<UIMessagePart.Image>().size)
        assertTrue(asked.toText(), asked.toText().contains("what are these"))
        assertFalse(asked.toText(), asked.toText().contains("send me his files"))
        assertEquals(stranger, RejectedSenderLog.latest()?.senderId)
        assertNull("nothing runs for the stranger", rig.drive { rig.koin.get<TelegramChatRepository>().getByChatId(stranger) })
        assertEquals("only the member's turn ran", 1, rig.provider.requests.count { it.streamed })
        assertTrue(telegram.sentTexts(stranger).isEmpty())
    }

    @Test
    fun `a lone short message goes at once, with no wait`() {
        val rig = rig()
        val bot = rig.bot(FakeTelegram())
        rig.provider.script(MODEL_ID, reply("Hi."))

        bot.dispatchUpdates(cfg, listOf(text(1, owner, owner, "hello")))

        assertFalse("nothing held for a lone message", bot.inboundBatcher.holds(owner, owner))
        val id = rig.conversationOf(owner)
        rig.awaitState(id, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Hi." } }
    }

    @Test
    fun `a text cut at Telegram's length limit waits for its continuation, and both are one turn`() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, reply("Read it all."))
        val firstPart = "word ".repeat(800).trim()

        bot.dispatchUpdates(cfg, listOf(text(1, owner, owner, firstPart)))
        assertTrue("a text this long waits for the rest", bot.inboundBatcher.holds(owner, owner))
        // The rest comes in the next getUpdates batch.
        bot.dispatchUpdates(cfg, listOf(text(2, owner, owner, "and that is the end")))

        val id = rig.conversationOf(owner)
        val done = rig.awaitState(id, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Read it all." } }
        val asked = done.currentMessages.users().single()
        assertTrue(asked.toText().startsWith(firstPart))
        assertTrue(asked.toText().endsWith("and that is the end"))
        assertEquals("one turn", 1, rig.provider.requests.count { it.streamed })
        assertTrue(telegram.sentTexts(owner).none { it.contains(bounce) })
    }

    private fun message(chatId: Long, text: String) =
        me.rerere.rikkahub.data.telegram.TelegramIncomingMessage(updateId = 900, messageId = 900, chatId = chatId, senderId = chatId, text = text)

    private fun ChatEngineRig.awaitReaction(telegram: FakeTelegram, messageId: Long) =
        awaitValue(30_000, { "message $messageId never queued" }) { telegram.reactionsOn(messageId).firstOrNull() }

    @Test
    fun `follow-ups run in the order they came, however slow the reaction under one of them`() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, reply("First answer.", pauseAfterChunk = 1), reply("Second answer."), reply("Third answer."))

        bot.dispatchUpdates(cfg, listOf(text(1, owner, owner, "plan the trip")))
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 30_000)
        // B's 👀 hangs on the network; C comes in meanwhile.
        val slow = java.util.concurrent.CountDownLatch(1)
        telegram.slowReactions[2L] = slow
        bot.dispatchUpdates(cfg, listOf(text(2, owner, owner, "book the hotel")))
        rig.awaitReaction(telegram, 2)
        bot.dispatchUpdates(cfg, listOf(text(3, owner, owner, "and a car")))
        rig.awaitReaction(telegram, 3)
        slow.countDown()
        rig.provider.gate(MODEL_ID, 1).release()

        val id = rig.conversationOf(owner)
        val done = rig.awaitState(id, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Third answer." } }
        assertEquals(
            listOf("plan the trip", "First answer.", "book the hotel", "Second answer.", "and a car", "Third answer."),
            done.currentMessages.map { it.toText() },
        )
    }

    @Test
    fun `a follow-up that waits too long is given back, not lost`() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        bot.queuedTurnWaitMs = 1_000
        rig.provider.script(MODEL_ID, reply("First answer.", pauseAfterChunk = 1))

        bot.dispatchUpdates(cfg, listOf(text(1, owner, owner, "plan the trip")))
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 30_000)
        bot.dispatchUpdates(cfg, listOf(text(2, owner, owner, "book the hotel")))

        rig.awaitValue(30_000, { "the follow-up was never given back" }) {
            telegram.sentTexts(owner).firstOrNull { it == TelegramBotService.QUEUED_NOT_PROCESSED }
        }
        assertEquals("the 👀 is taken off", listOf(TelegramBotService.QUEUED_REACTION, null), telegram.reactionsOn(2))
        rig.awaitValue(30_000, { "the given-back follow-up stayed on the lost record: ${pending(rig)}" }) {
            true.takeIf { pending(rig).none { it.second == 2L } }
        }
        rig.provider.gate(MODEL_ID, 1).release()
        val id = rig.conversationOf(owner)
        val done = rig.awaitState(id, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "First answer." } }
        assertEquals("it never reached the agent", 1, done.currentMessages.users().size)
    }

    @Test
    fun `stop gives back the follow-ups waiting behind the turn`() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, reply("First answer.", pauseAfterChunk = 1))

        bot.dispatchUpdates(cfg, listOf(text(1, owner, owner, "plan the trip")))
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 30_000)
        bot.dispatchUpdates(cfg, listOf(text(2, owner, owner, "book the hotel")))
        rig.awaitReaction(telegram, 2)

        rig.drive(timeoutMs = 30_000) { bot.handleBuiltInCommand(cfg, message(owner, "/stop")) }

        rig.awaitValue(30_000, { "the stopped follow-up was never given back" }) {
            telegram.sentTexts(owner).firstOrNull { it == TelegramBotService.QUEUED_NOT_PROCESSED }
        }
        assertEquals(1, rig.provider.requests.count { it.streamed })
    }

    @Test
    fun `stop, new and the bot's removal drop pieces still held for the rest of a text`() {
        val rig = rig()
        val bot = rig.bot(FakeTelegram())
        val longText = "word ".repeat(800).trim()

        bot.dispatchUpdates(cfg, listOf(text(1, owner, owner, longText)))
        assertTrue(bot.inboundBatcher.holds(owner, owner))
        rig.drive(timeoutMs = 30_000) { bot.handleBuiltInCommand(cfg, message(owner, "/stop")) }
        assertFalse("/stop drops it", bot.inboundBatcher.holds(owner, owner))

        bot.dispatchUpdates(cfg, listOf(text(2, owner, owner, longText)))
        rig.drive(timeoutMs = 30_000) { bot.handleBuiltInCommand(cfg, message(owner, "/new")) }
        assertFalse("/new drops it", bot.inboundBatcher.holds(owner, owner))

        bot.dispatchUpdates(cfg, listOf(text(3, group, other, longText)))
        bot.dispatchUpdates(
            cfg,
            listOf(
                Json.parseToJsonElement(
                    """{"update_id":4,"my_chat_member":{"chat":{"id":$group,"type":"group"},"date":0,""" +
                        """"from":{"id":$other,"first_name":"Member"},"new_chat_member":{"status":"left","user":{"id":1,"first_name":"Bot"}}}}""",
                ).jsonObject,
            ),
        )
        rig.awaitValue(30_000, { "the removal never dropped it" }) { true.takeIf { !bot.inboundBatcher.holds(group, other) } }

        // Well past the wait: nothing that was held ever runs.
        rig.drive(timeoutMs = 30_000) { kotlinx.coroutines.delay(INBOUND_MAX_WAIT_MS + 500) }
        assertTrue("no turn ran: ${rig.provider.requests.size}", rig.provider.requests.isEmpty())
        assertNull("the removed group is not linked again", rig.drive { rig.koin.get<TelegramChatRepository>().getByChatId(group) })
    }

    private fun heldNotices(telegram: FakeTelegram, chatId: Long) =
        telegram.sentTexts(chatId).filter { it.contains("still being collected") }

    @Test
    fun `new in a backlog drops only what was held before it, says which once, and the album after it runs`() {
        sharedInboxRootOverride = kotlin.io.path.createTempDirectory("tg-inbox").toFile()
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, reply("Two receipts."))
        val longText = "word ".repeat(800).trim()

        // After a network gap, one getUpdates batch: a long text (held for its rest), /new, then an album.
        bot.dispatchUpdates(
            cfg,
            listOf(
                text(1, owner, owner, longText),
                text(2, owner, owner, "/new"),
                photo(3, owner, owner, "p1", album = "a1"),
                photo(4, owner, owner, "p2", album = "a1", caption = "add these up"),
            ),
        )

        val id = rig.conversationOf(owner)
        val done = rig.awaitState(id, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Two receipts." } }
        val asked = done.currentMessages.users().single()
        assertEquals(2, asked.parts.filterIsInstance<UIMessagePart.Image>().size)
        assertTrue(asked.toText(), asked.toText().contains("add these up"))
        assertFalse("the text held before /new never runs", asked.toText().contains("word word"))
        assertEquals("one turn", 1, rig.provider.requests.count { it.streamed })
        val notices = heldNotices(telegram, owner)
        assertEquals("one notice: $notices", 1, notices.size)
        assertTrue(notices.single(), notices.single().startsWith("⚠️ /new came while this message was"))
        assertTrue(notices.single(), notices.single().contains("\n• “word word"))
        assertFalse("the album after /new is not named", notices.single().contains("photo"))
    }

    @Test
    fun `stop in a backlog drops the album held before it, says which once, and the album after it runs`() {
        sharedInboxRootOverride = kotlin.io.path.createTempDirectory("tg-inbox").toFile()
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, reply("The second album."))

        bot.dispatchUpdates(
            cfg,
            listOf(
                photo(1, owner, owner, "a", album = "first", caption = "first album"),
                photo(2, owner, owner, "b", album = "first"),
                text(3, owner, owner, "/stop"),
                photo(4, owner, owner, "c", album = "second", caption = "second album"),
                photo(5, owner, owner, "d", album = "second"),
            ),
        )

        val id = rig.conversationOf(owner)
        val done = rig.awaitState(id, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "The second album." } }
        val asked = done.currentMessages.users().single()
        assertEquals(2, asked.parts.filterIsInstance<UIMessagePart.Image>().size)
        assertTrue(asked.toText(), asked.toText().contains("second album"))
        assertFalse(asked.toText(), asked.toText().contains("first album"))
        assertEquals("one turn", 1, rig.provider.requests.count { it.streamed })
        val notices = heldNotices(telegram, owner)
        assertEquals("one notice for the whole album: $notices", 1, notices.size)
        assertTrue(notices.single(), notices.single().startsWith("⚠️ /stop came while this message was"))
        assertTrue(notices.single(), notices.single().contains("\n• 2 photos with “first album”"))
        // Dropped with a notice, or answered: nothing is left for a lost-message notice.
        rig.awaitValue(30_000, { "still on record: ${pending(rig)}" }) { true.takeIf { pending(rig).isEmpty() } }
    }

    /** The accepted-message record (I12) as a fresh process would read it: chat and message ids. */
    private fun pending(rig: ChatEngineRig) = TelegramLostTurns(rig.app).pending().map { it.chatId to it.messageId }.sortedBy { it.second }

    @Test
    fun `a piece held for its album and a follow-up waiting its turn are owned up to after a kill`() {
        sharedInboxRootOverride = kotlin.io.path.createTempDirectory("tg-inbox").toFile()
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, reply("First answer.", pauseAfterChunk = 1), reply("Another answer."), reply("A third answer."))

        bot.dispatchUpdates(cfg, listOf(text(1, owner, owner, "plan the trip")))
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 30_000)
        // A follow-up waits behind the running turn...
        bot.dispatchUpdates(cfg, listOf(text(2, owner, owner, "book the hotel")))
        rig.awaitReaction(telegram, 2)
        // The next start's service, made now: the album piece below is only held for a moment.
        val restarted = rig.bot(telegram)
        // ...and in the group, the first photo of an album waits for the rest.
        bot.dispatchUpdates(cfg, listOf(photo(3, group, other, "g1", album = "ga")))
        assertTrue(bot.inboundBatcher.holds(group, other))

        // The process is killed here. All three were accepted (the offset is past them) and none
        // was dealt with: all three are on record.
        assertEquals(listOf(owner to 1L, owner to 2L, group to 3L), pending(rig))

        // The next start reads the record and owns up, once in each chat.
        rig.drive(timeoutMs = 30_000) { restarted.reportLostMessages(startedAtMs = System.currentTimeMillis() + 1) }
        val lostNotices = { chatId: Long -> telegram.sentTexts(chatId).filter { it.startsWith("I lost") } }
        assertEquals(
            listOf("I lost 2 of your messages, starting with this one: the app was closed before I was done with them. Please send them again."),
            lostNotices(owner),
        )
        assertEquals(
            listOf("I lost this message: the app was closed before I was done with it. Please send it again."),
            lostNotices(group),
        )
        assertTrue("told, so not told again", pending(rig).isEmpty())
    }

    @Test
    fun `an album whose caption starts with a slash is one message, not a command`() {
        val rig = rig()
        val bot = rig.bot(FakeTelegram())
        rig.provider.script(MODEL_ID, reply("Two screenshots."))

        bot.dispatchUpdates(
            cfg,
            listOf(
                photo(1, group, other, "o1", album = "a1", caption = "/model looks wrong here"),
                photo(2, group, other, "o2", album = "a1"),
            ),
        )

        val id = rig.conversationOf(group)
        val done = rig.awaitState(id, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Two screenshots." } }
        val asked = done.currentMessages.users().single()
        assertEquals(2, asked.parts.filterIsInstance<UIMessagePart.Image>().size)
        assertTrue(asked.toText(), asked.toText().contains("/model looks wrong here"))
    }

    @Test
    fun `pieces merge in order and only an allowed sender's non-command message is held`() {
        val m = { id: Long, text: String, photos: List<String> ->
            me.rerere.rikkahub.data.telegram.TelegramIncomingMessage(
                updateId = id, messageId = id, chatId = owner, senderId = owner, text = text, photoFileIds = photos, mediaGroupId = "a",
            )
        }
        val merged = mergeIncoming(listOf(m(3, "", listOf("c")), m(1, "", listOf("a")), m(2, "the caption", listOf("b"))))
        assertEquals(listOf("a", "b", "c"), merged.photoFileIds)
        assertEquals("the caption", merged.text)
        assertEquals("replies go under the first piece", 1L, merged.messageId)

        val plain = { text: String -> m(1, text, emptyList()).copy(mediaGroupId = null) }
        assertTrue(holdsForBatch(plain("hello"), cfg.whitelist))
        assertFalse("a command runs at once", holdsForBatch(plain("/stop"), cfg.whitelist))
        assertTrue("an album's caption is a caption", holdsForBatch(m(1, "/stop", listOf("a")), cfg.whitelist))
        assertFalse("a stranger is refused at once", holdsForBatch(plain("hello").copy(chatId = stranger, senderId = stranger), cfg.whitelist))

        val lone = m(1, "hello", emptyList()).copy(mediaGroupId = null)
        assertFalse("a lone message goes at once", expectsMorePieces(lone, piecesInBatch = 1, batchWaiting = false))
        assertTrue("an album piece", expectsMorePieces(lone.copy(mediaGroupId = "a"), piecesInBatch = 1, batchWaiting = false))
        assertTrue("a text at the split length", expectsMorePieces(lone.copy(text = "x".repeat(SPLIT_HINT_CHARS)), piecesInBatch = 1, batchWaiting = false))
        assertTrue("more from them in this batch", expectsMorePieces(lone, piecesInBatch = 2, batchWaiting = false))
        assertTrue("a batch of theirs is waiting", expectsMorePieces(lone, piecesInBatch = 1, batchWaiting = true))
    }

    @Test
    fun `stop in a backlog gives back the follow-up sent before it and answers the one sent after it`() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, reply("First answer.", pauseAfterChunk = 1), reply("After the stop."))

        bot.dispatchUpdates(cfg, listOf(text(1, owner, owner, "plan the trip")))
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 30_000)
        // Both wait behind the running turn before the /stop that came between them (update 3) is handled.
        bot.dispatchUpdates(cfg, listOf(text(2, owner, owner, "book the hotel")))
        rig.awaitReaction(telegram, 2)
        bot.dispatchUpdates(cfg, listOf(text(4, owner, owner, "and a car")))
        rig.awaitReaction(telegram, 4)

        val stop = me.rerere.rikkahub.data.telegram.TelegramIncomingMessage(updateId = 3, messageId = 3, chatId = owner, senderId = owner, text = "/stop")
        rig.drive(timeoutMs = 30_000) { bot.handleBuiltInCommand(cfg, stop) }

        val id = rig.conversationOf(owner)
        val done = rig.awaitState(id, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "After the stop." } }
        assertTrue("the one after the /stop ran", done.currentMessages.any { it.toText() == "and a car" })
        assertFalse("the one before it did not", done.currentMessages.any { it.toText() == "book the hotel" })
        assertEquals(
            "only the one before it is given back",
            1,
            telegram.sentTexts(owner).count { it == TelegramBotService.QUEUED_NOT_PROCESSED },
        )
    }

    @Test
    fun `new in a backlog gives back the follow-up before it and starts the fresh chat with the one after it`() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, reply("First answer.", pauseAfterChunk = 1), reply("Fresh answer."))

        bot.dispatchUpdates(cfg, listOf(text(1, owner, owner, "plan the trip")))
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 30_000)
        val old = rig.conversationOf(owner)
        bot.dispatchUpdates(cfg, listOf(text(2, owner, owner, "book the hotel")))
        rig.awaitReaction(telegram, 2)
        bot.dispatchUpdates(cfg, listOf(text(4, owner, owner, "a new topic")))
        rig.awaitReaction(telegram, 4)

        val newCommand = me.rerere.rikkahub.data.telegram.TelegramIncomingMessage(updateId = 3, messageId = 3, chatId = owner, senderId = owner, text = "/new")
        rig.drive(timeoutMs = 30_000) { bot.handleBuiltInCommand(cfg, newCommand) }

        val fresh = rig.conversationOf(owner)
        assertTrue("the message after /new starts the fresh chat", fresh != old)
        val done = rig.awaitState(fresh, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Fresh answer." } }
        assertEquals(listOf("a new topic", "Fresh answer."), done.currentMessages.map { it.toText() })
        assertEquals(
            "only the one before it is given back",
            1,
            telegram.sentTexts(owner).count { it == TelegramBotService.QUEUED_NOT_PROCESSED },
        )
    }

    @Test
    fun `stop with only a held message to drop does not say there was nothing to stop`() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        val longText = "word ".repeat(800).trim()

        bot.dispatchUpdates(cfg, listOf(text(1, owner, owner, longText)))
        rig.drive(timeoutMs = 30_000) { bot.handleBuiltInCommand(cfg, message(owner, "/stop")) }

        val texts = telegram.sentTexts(owner)
        assertTrue(texts.toString(), texts.any { it.contains("still being collected") })
        assertFalse(texts.toString(), texts.any { it.contains("Nothing to stop") })
    }

    @Test
    fun `a message that fails before its turn is told so at once, not by the next start`() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        // Something before the turn throws (here the rate check's clock).
        bot.inboundRateLimiter = InboundRateLimiter(now = { error("clock unreadable") })
        val longText = "word ".repeat(800).trim()

        // Held and merged, so on the accepted record before it is handled.
        bot.dispatchUpdates(cfg, listOf(text(1, owner, owner, longText), text(2, owner, owner, "and the rest")))

        rig.awaitValue(30_000, { "never told: ${telegram.sentTexts(owner)}" }) {
            telegram.sentTexts(owner).firstOrNull { it == TelegramBotService.QUEUED_NOT_PROCESSED }
        }
        rig.awaitValue(30_000, { "still on record, for a false lost-message notice: ${pending(rig)}" }) {
            true.takeIf { pending(rig).none { it.first == owner } }
        }
    }

    @Test
    fun `a follow-up's eyes come off when its turn starts`() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, reply("First answer.", pauseAfterChunk = 1), reply("Second answer."))

        bot.dispatchUpdates(cfg, listOf(text(1, owner, owner, "plan the trip")))
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 30_000)
        bot.dispatchUpdates(cfg, listOf(text(2, owner, owner, "book the hotel")))
        rig.awaitReaction(telegram, 2)
        rig.provider.gate(MODEL_ID, 1).release()

        val id = rig.conversationOf(owner)
        rig.awaitState(id, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Second answer." } }
        rig.awaitValue(30_000, { "the 👀 stayed: ${telegram.reactionsOn(2)}" }) {
            true.takeIf { telegram.reactionsOn(2) == listOf(TelegramBotService.QUEUED_REACTION, null) }
        }
    }

    @Test
    fun `the bot's removal leaves nothing of that chat on record, though no notice reaches it`() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, reply("Group answer.", pauseAfterChunk = 1))

        bot.dispatchUpdates(cfg, listOf(text(1, group, other, "plan the trip")))
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 30_000)
        bot.dispatchUpdates(cfg, listOf(text(2, group, other, "book the hotel")))
        rig.awaitReaction(telegram, 2)
        assertTrue(pending(rig).any { it == group to 2L })

        // Removed from the group: from now on every call into it is refused.
        telegram.refusedChats += group
        bot.dispatchUpdates(
            cfg,
            listOf(
                Json.parseToJsonElement(
                    """{"update_id":3,"my_chat_member":{"chat":{"id":$group,"type":"group"},"date":0,""" +
                        """"from":{"id":$other,"first_name":"Member"},"new_chat_member":{"status":"left","user":{"id":1,"first_name":"Bot"}}}}""",
                ).jsonObject,
            ),
        )

        rig.awaitValue(30_000, { "still on record, for a day of notices into a chat it left: ${pending(rig)}" }) {
            true.takeIf { pending(rig).none { it.first == group } }
        }
        rig.provider.gate(MODEL_ID, 1).release()
    }

    /**
     * The message sent after a command (update 4) already runs, held mid-answer, when the command
     * (update 3) is handled: a backlog the later message won. The first turn has ended.
     */
    private fun ChatEngineRig.laterMessageRunning(bot: TelegramBotService): Uuid {
        provider.script(MODEL_ID, reply("First answer."), reply("Later answer.", pauseAfterChunk = 1))
        bot.dispatchUpdates(cfg, listOf(text(1, owner, owner, "plan the trip")))
        val id = conversationOf(owner)
        awaitState(id, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "First answer." } }
        awaitValue(30_000, { "the first turn never ended" }) { true.takeIf { bot.turnJobs[owner] == null } }
        bot.dispatchUpdates(cfg, listOf(text(4, owner, owner, "and a car")))
        awaitGate(provider.gate(MODEL_ID, 2), timeoutMs = 30_000)
        return id
    }

    /** A background helper of [parent], running, started at [startedAtMs]. */
    private fun ChatEngineRig.helperOf(parent: Uuid, startedAtMs: Long): kotlinx.coroutines.Job = kotlinx.coroutines.Job().also { job ->
        koin.get<me.rerere.rikkahub.subagent.SubAgentRegistry>().addPending(
            me.rerere.rikkahub.subagent.SubAgentRun(
                id = "sub-${Uuid.random()}", parentChatId = parent.toString(), parentAssistantId = "his", label = "research",
                task = "look it up", modelId = null, tools = null, runInBackground = true, timeoutSeconds = 60, maxTrips = 5,
                status = me.rerere.rikkahub.subagent.SubAgentStatus.RUNNING, startedAtMs = startedAtMs,
            ),
            job,
        )
    }

    @Test
    fun `stop handled after the message sent after it already runs leaves that message alone`() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        val id = rig.laterMessageRunning(bot)
        assertNull("a turn is one before the command only by its update", bot.turnAfter(owner, from = 5))
        assertTrue(bot.turnAfter(owner, from = 3) != null)

        val stop = me.rerere.rikkahub.data.telegram.TelegramIncomingMessage(updateId = 3, messageId = 3, chatId = owner, senderId = owner, text = "/stop")
        rig.drive(timeoutMs = 30_000) { bot.handleBuiltInCommand(cfg, stop) }
        rig.provider.gate(MODEL_ID, 2).release()

        rig.awaitState(id, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Later answer." } }
        val texts = telegram.sentTexts(owner)
        assertTrue(texts.toString(), texts.any { it == "🛑 Nothing to stop: the message after this /stop is being answered." })
    }

    @Test
    fun `new handled after the message sent after it already runs leaves that message alone`() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        val id = rig.laterMessageRunning(bot)

        val newCommand = me.rerere.rikkahub.data.telegram.TelegramIncomingMessage(updateId = 3, messageId = 3, chatId = owner, senderId = owner, text = "/new")
        rig.drive(timeoutMs = 30_000) { bot.handleBuiltInCommand(cfg, newCommand) }
        rig.provider.gate(MODEL_ID, 2).release()

        rig.awaitState(id, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Later answer." } }
        assertNull("the chat is unbound: the next message starts fresh", rig.drive { rig.koin.get<TelegramChatRepository>().getByChatId(owner) })
    }

    @Test
    fun `stop in that backlog still stops the helpers started before the message after it, not that message's own`() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        val id = rig.laterMessageRunning(bot)
        // One the first turn left running in the background, and one the message after the /stop started.
        val earlier = rig.helperOf(id, startedAtMs = 0L)
        val its = rig.helperOf(id, startedAtMs = System.currentTimeMillis() + 60_000L)

        val stop = me.rerere.rikkahub.data.telegram.TelegramIncomingMessage(updateId = 3, messageId = 3, chatId = owner, senderId = owner, text = "/stop")
        rig.drive(timeoutMs = 30_000) { bot.handleBuiltInCommand(cfg, stop) }
        rig.provider.gate(MODEL_ID, 2).release()

        assertTrue("the earlier helper stopped", earlier.isCancelled)
        assertFalse("the later message's own helper runs on", its.isCancelled)
        val texts = telegram.sentTexts(owner)
        assertTrue(texts.toString(), texts.any { it == "🛑 Stopped what came before this /stop. The message after it is being answered." })
        assertFalse("never \"Nothing to stop\" with a helper running", texts.any { it.startsWith("🛑 Nothing to stop") })
        rig.awaitState(id, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Later answer." } }
    }

    @Test
    fun `stop after a new that left the message after it in the old chat still stops what that message left running`() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        val old = rig.laterMessageRunning(bot)
        me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.grantForChat(old, "web_fetch")

        val newCommand = me.rerere.rikkahub.data.telegram.TelegramIncomingMessage(updateId = 3, messageId = 3, chatId = owner, senderId = owner, text = "/new")
        rig.drive(timeoutMs = 30_000) { bot.handleBuiltInCommand(cfg, newCommand) }
        assertTrue("a clean approval slate", me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.listForChat(old).isEmpty())
        // A helper the message after the /new starts in the old chat, then its turn ends.
        val its = rig.helperOf(old, startedAtMs = System.currentTimeMillis())
        rig.provider.gate(MODEL_ID, 2).release()
        rig.awaitState(old, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Later answer." } }
        rig.awaitValue(30_000, { "that message's turn never ended" }) { true.takeIf { bot.turnJobs[owner] == null } }

        val stop = me.rerere.rikkahub.data.telegram.TelegramIncomingMessage(updateId = 5, messageId = 5, chatId = owner, senderId = owner, text = "/stop")
        rig.drive(timeoutMs = 30_000) { bot.handleBuiltInCommand(cfg, stop) }

        assertTrue("the helper it left running stopped", its.isCancelled)
        val texts = telegram.sentTexts(owner)
        assertFalse(texts.toString(), texts.any { it.startsWith("🛑 Nothing to stop") })
    }

    /** /new (update 3) handled while the message after it (update 4) runs in [old]; then that turn ends. Returns its helper. */
    private fun ChatEngineRig.newThenLaterTurnEnds(bot: TelegramBotService, old: Uuid): kotlinx.coroutines.Job {
        val newCommand = me.rerere.rikkahub.data.telegram.TelegramIncomingMessage(updateId = 3, messageId = 3, chatId = owner, senderId = owner, text = "/new")
        drive(timeoutMs = 30_000) { bot.handleBuiltInCommand(cfg, newCommand) }
        assertNull("its turn still runs", bot.strandedConversations[owner]!!.endedAtMs)
        val its = helperOf(old, startedAtMs = System.currentTimeMillis())
        provider.gate(MODEL_ID, 2).release()
        awaitState(old, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Later answer." } }
        awaitValue(30_000, { "that message's turn never ended" }) { true.takeIf { bot.turnJobs[owner] == null } }
        assertNotNull("its end is on the record", bot.strandedConversations[owner]!!.endedAtMs)
        return its
    }

    @Test
    fun `once that message's turn has ended, a stop here stops what it left running, never his reply in the old chat`() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        val old = rig.laterMessageRunning(bot)
        val its = rig.newThenLaterTurnEnds(bot, old)
        // He goes on in the old chat in the app: a reply still being written, and a helper of its own.
        rig.provider.script(MODEL_ID, reply("Hotel answer.", pauseAfterChunk = 1))
        rig.send(old, "and the hotel")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 3), timeoutMs = 30_000)
        val his = rig.helperOf(old, startedAtMs = System.currentTimeMillis())

        val stop = me.rerere.rikkahub.data.telegram.TelegramIncomingMessage(updateId = 5, messageId = 5, chatId = owner, senderId = owner, text = "/stop")
        rig.drive(timeoutMs = 30_000) { bot.handleBuiltInCommand(cfg, stop) }

        assertTrue("what that message left running stopped", its.isCancelled)
        assertFalse("his own helper there runs on", his.isCancelled)
        rig.provider.gate(MODEL_ID, 3).release()
        rig.awaitState(old, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Hotel answer." } }
        assertFalse("his reply there was never stopped", rig.provider.cancelled.contains("$MODEL_ID#3"))
    }

    @Test
    fun `stop in a backlog after that message's turn ended still stops what it left running`() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        val old = rig.laterMessageRunning(bot)
        val its = rig.newThenLaterTurnEnds(bot, old)
        // The message after the /stop (update 6) already runs, in the fresh chat, when the /stop (update 5) is handled.
        rig.provider.script(MODEL_ID, reply("Fresh answer.", pauseAfterChunk = 1))
        bot.dispatchUpdates(cfg, listOf(text(6, owner, owner, "and a hotel")))
        rig.awaitGate(rig.provider.gate(MODEL_ID, 3), timeoutMs = 30_000)

        val stop = me.rerere.rikkahub.data.telegram.TelegramIncomingMessage(updateId = 5, messageId = 5, chatId = owner, senderId = owner, text = "/stop")
        rig.drive(timeoutMs = 30_000) { bot.handleBuiltInCommand(cfg, stop) }
        rig.provider.gate(MODEL_ID, 3).release()

        assertTrue("what the message after the /new left running stopped", its.isCancelled)
        val texts = telegram.sentTexts(owner)
        assertTrue(texts.toString(), texts.any { it == "🛑 Stopped what came before this /stop. The message after it is being answered." })
        val fresh = rig.conversationOf(owner)
        rig.awaitState(fresh, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Fresh answer." } }
    }

    @Test
    fun `a new from a chat that shares the old conversation with one other chat stops nothing of the other's there`() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        rig.provider.script(MODEL_ID, reply("First answer."), reply("Later answer.", pauseAfterChunk = 1))
        bot.dispatchUpdates(cfg, listOf(text(1, other, other, "plan the trip")))
        val shared = rig.conversationOf(other)
        rig.awaitState(shared, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "First answer." } }
        rig.awaitValue(30_000, { "the first turn never ended" }) { true.takeIf { bot.turnJobs[other] == null } }
        // His own chat is bound to the same conversation, and a turn of his started a helper there.
        rig.drive {
            rig.koin.get<TelegramChatRepository>().upsert(
                me.rerere.rikkahub.data.db.entity.TelegramChatEntity(chatId = owner, conversationId = shared.toString(), createdAtMs = 1, lastMessageAtMs = 1),
            )
        }
        val his = rig.helperOf(shared, startedAtMs = 0L)
        // The other chat's message after its /new already runs there when the /new is handled.
        bot.dispatchUpdates(cfg, listOf(text(4, other, other, "and a car")))
        rig.awaitGate(rig.provider.gate(MODEL_ID, 2), timeoutMs = 30_000)

        val newCommand = me.rerere.rikkahub.data.telegram.TelegramIncomingMessage(updateId = 3, messageId = 3, chatId = other, senderId = other, text = "/new")
        rig.drive(timeoutMs = 30_000) { bot.handleBuiltInCommand(cfg, newCommand) }
        rig.provider.gate(MODEL_ID, 2).release()

        assertFalse("his helper in the conversation they share runs on", his.isCancelled)
        assertNull("nothing there is this chat's to stop later", bot.strandedConversations[other])
        rig.awaitState(shared, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Later answer." } }
    }

    @Test
    fun `a turn that ended before the new recorded it is on the record as ended`() {
        // M-1: the message after the /new may finish between the /new finding it and recording it; its
        // own end then found no record to mark, and a later /stop stopped the whole old chat.
        val rig = rig()
        val bot = rig.bot(FakeTelegram())
        val ended = TelegramBotService.RunningTurn(updateId = 4, startedAtMs = 0L)

        bot.recordStranded(owner, Uuid.random(), ended)

        assertNotNull("a later /stop reaches only what that turn started", bot.strandedConversations[owner]!!.endedAtMs)
    }
}

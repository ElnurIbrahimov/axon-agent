package me.rerere.rikkahub.service

import android.app.Application
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid
import kotlinx.coroutines.Job
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.TelegramOwnerChat
import me.rerere.rikkahub.data.ai.tools.local.AgentPause
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import me.rerere.rikkahub.data.repository.TelegramChatRepository
import me.rerere.rikkahub.data.telegram.TelegramBotClient
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import me.rerere.rikkahub.data.telegram.TelegramCallbackQuery
import me.rerere.rikkahub.data.telegram.TelegramIncomingMessage
import me.rerere.rikkahub.data.telegram.AttachmentKind
import me.rerere.rikkahub.data.telegram.TelegramAttachment
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.service.TelegramBotService.Companion.SlashCommandLog
import me.rerere.rikkahub.subagent.SubAgentRegistry
import me.rerere.rikkahub.subagent.SubAgentRun
import me.rerere.rikkahub.subagent.SubAgentStatus
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.runner.RunWith
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Group E fix round 5, N13 (his decision, binding): the bot's own paths that need no model are his
 * alone too. From someone else's chat his built-in commands are refused and nothing runs, his
 * buttons (model picker, doctor, ask_user) are refused, a /stop in a chat bound to his room stops
 * only that chat's own turn, and their files never land in his shared storage. His own chat keeps
 * every command.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TelegramOwnerOnlyTest {

    private var rig: ChatEngineRig? = null
    private val owner = 7L
    private val other = 42L
    private val cfg = TelegramBotConfig(defaultChatId = owner, whitelist = setOf(owner, other))
    private val ownerLookup = TelegramOwnerChat.lookup
    private val marked = mutableListOf<Uuid>()
    private val secondModel = Model(modelId = "rig-model-2", displayName = "Second", abilities = listOf(ModelAbility.TOOL))
    private val services = mutableListOf<org.robolectric.android.controller.ServiceController<TelegramBotService>>()

    @After
    fun tearDown() {
        TelegramOwnerChat.lookup = ownerLookup
        AgentPause.resume()
        marked.forEach(HeadlessConversations::unmark)
        // onDestroy cancels the service's own scope. Without it, the jobs a turn launched there
        // outlived the test, threw into later tests once the rig's database and Koin were gone,
        // and kept the whole rig reachable.
        services.forEach { runCatching { it.destroy() } }
        rig?.close()
        sharedInboxRootOverride?.deleteRecursively()
        sharedInboxRootOverride = null
    }

    private fun rig(): ChatEngineRig = ChatEngineRig { s ->
        s.copy(providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + secondModel) })
    }.also { rig = it }

    /**
     * The bot over the rig's engine. Its Telegram client reaches nothing (a closed local port as its
     * proxy) unless [telegram] answers its calls in place.
     */
    private fun ChatEngineRig.bot(telegram: Interceptor? = null): TelegramBotService {
        koin.loadModules(
            listOf(
                module {
                    single {
                        TelegramBotClient(
                            tokenProvider = { "0:test" },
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

    /** The Bot API answered in place: every call is recorded, and a file is a few bytes of PNG. */
    private class FakeTelegram : Interceptor {
        val calls = CopyOnWriteArrayList<Pair<String, String>>()
        private val messageIds = AtomicLong(100)

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val path = request.url.encodedPath
            val method = path.substringAfterLast('/')
            calls += method to request.body?.let { body -> Buffer().also { body.writeTo(it) }.readUtf8() }.orEmpty()
            val (type, bytes) = when {
                path.startsWith("/file/") -> "image/png" to byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
                method == "getFile" -> JSON to """{"ok":true,"result":{"file_id":"f","file_path":"files/file_1.png"}}""".toByteArray()
                method in ANSWERS_TRUE -> JSON to """{"ok":true,"result":true}""".toByteArray()
                else -> JSON to """{"ok":true,"result":{"message_id":${messageIds.incrementAndGet()},"date":0,"chat":{"id":0,"type":"private"}}}""".toByteArray()
            }
            return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(bytes.toResponseBody(type.toMediaType())).build()
        }

        /** The texts sent to [chatId], in order. */
        fun sentTexts(chatId: Long): List<String> = calls.filter { it.first == "sendMessage" }
            .map { Json.parseToJsonElement(it.second).jsonObject }
            .filter { it["chat_id"]?.jsonPrimitive?.longOrNull == chatId }
            .map { it["text"]!!.jsonPrimitive.content }

        companion object {
            const val JSON = "application/json"
            val ANSWERS_TRUE = setOf("answerCallbackQuery", "sendChatAction", "setMyCommands", "deleteMyCommands", "setMessageReaction", "deleteMessage")
        }
    }

    private fun ChatEngineRig.subAgentOf(parent: Uuid): Job = Job().also { job ->
        koin.get<SubAgentRegistry>().addPending(
            SubAgentRun(
                id = "sub-${Uuid.random()}", parentChatId = parent.toString(), parentAssistantId = "his", label = "research",
                task = "look it up", modelId = null, tools = null, runInBackground = true, timeoutSeconds = 60, maxTrips = 5,
                status = SubAgentStatus.RUNNING, startedAtMs = 0,
            ),
            job,
        )
    }

    private fun message(chatId: Long, text: String) =
        TelegramIncomingMessage(updateId = 1, messageId = 1, chatId = chatId, senderId = chatId, text = text)

    private fun ChatEngineRig.room(vararg boundTo: Long): Uuid {
        val id = newChat()
        drive {
            service.updateConversationState(id) { c -> c.copy(roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId) }
            service.persistLiveState(id)
            // On disk, so /room lists it.
            if (repo.getConversationById(id) == null) repo.insertConversation(service.getConversationFlow(id).value)
            val chats = koin.get<TelegramChatRepository>()
            boundTo.forEach { chats.upsert(TelegramChatEntity(chatId = it, conversationId = id.toString(), createdAtMs = 0, lastMessageAtMs = 0)) }
        }
        return id
    }

    private fun ChatEngineRig.chatModelId(): Uuid? = drive {
        me.rerere.rikkahub.data.datastore.loadedSettings(settings.settingsFlow).getCurrentAssistant().chatModelId
    }

    @Test
    fun othersChatCannotRunHisCommands() {
        val rig = rig()
        val bot = rig.bot()
        rig.room()
        val modelBefore = rig.chatModelId()
        listOf("/screen", "/room 1", "/pending", "/model confirm rig-model-2", "/doctor", "/status", "/runs", "/pause").forEach { command ->
            assertTrue(command, rig.drive { bot.handleBuiltInCommand(cfg, message(other, command)) })
        }
        assertTrue("nothing ran: ${SlashCommandLog.recent(other, 60_000)}", SlashCommandLog.recent(other, 60_000).isEmpty())
        assertNull("no room was bound to that chat", rig.drive { rig.koin.get<TelegramChatRepository>().getByChatId(other) })
        assertFalse("his agent was not paused", AgentPause.isPaused)
        assertEquals("his model did not change", modelBefore, rig.chatModelId())
    }

    @Test
    fun hisOwnChatStillRunsThem() {
        val rig = rig()
        val bot = rig.bot()
        val room = rig.room()
        assertTrue(rig.drive { bot.handleBuiltInCommand(cfg, message(owner, "/room 1")) })
        assertTrue(rig.drive { bot.handleBuiltInCommand(cfg, message(owner, "/status")) })
        assertEquals(room.toString(), rig.drive { rig.koin.get<TelegramChatRepository>().getByChatId(owner) }?.conversationId)
        assertEquals(listOf("/room 1", "/status"), SlashCommandLog.recent(owner, 60_000).map { it.first })
    }

    /** The model picker's button from someone else's chat changes nothing; from his it switches. */
    @Test
    fun othersChatCannotPickHisModel() {
        val rig = rig()
        val bot = rig.bot()
        val modelBefore = rig.chatModelId()
        fun tap(chatId: Long) {
            val token = ModelPickRegistry.register(secondModel.id.toString())
            // The client reaches nothing, so the picker's own confirmation throws after the switch.
            rig.drive { runCatching { bot.handleCallbackQuery(cfg, TelegramCallbackQuery(1, "cb", chatId, 1, chatId, "${MODEL_CB_PREFIX}$token")) } }
        }
        tap(other)
        assertEquals(modelBefore, rig.chatModelId())
        tap(owner)
        assertEquals(secondModel.id, rig.chatModelId())
    }

    /** Someone in a chat bound to his room sends /stop while the room is answering: it keeps answering. */
    @Test
    fun stopFromAChatBoundToHisRoomLeavesTheRoomRunning() {
        val rig = rig()
        val bot = rig.bot()
        val id = rig.room(owner, other)
        rig.provider.script(MODEL_ID, reply("A long answer from the room.", pauseAfterChunk = 1))
        rig.send(id, "plan the trip")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))
        rig.drive { bot.handleStopCommand(other) }
        assertTrue("the room still answers", id in rig.service.generatingConversationIds())
        rig.provider.gate(MODEL_ID, 1).release()
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.lastOrNull()?.toText() == "A long answer from the room." }
        rig.awaitIdle(id, timeoutMs = 10_000)
    }

    @Test
    fun stopFromHisOwnChatStillStopsHisRoom() {
        val rig = rig()
        val bot = rig.bot()
        val id = rig.room(owner, other)
        rig.provider.script(MODEL_ID, reply("A long answer from the room.", pauseAfterChunk = 1))
        rig.send(id, "plan the trip")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))
        rig.drive { bot.handleStopCommand(owner) }
        rig.awaitIdle(id, timeoutMs = 10_000)
        assertFalse(id in rig.service.generatingConversationIds())
    }

    @Test
    fun aFutureBuiltInIsHisAloneByDefault() {
        assertTrue(builtInRefused("/newthing", other, owner))
        assertFalse(builtInRefused("/newthing", owner, owner))
        OPEN_BUILT_INS.forEach { assertFalse(it, builtInRefused(it, other, owner)) }
        assertTrue("no owner chat set: no chat is his", builtInRefused("/status", owner, null))
    }

    @Test
    fun onlyApprovalButtonsAnswerSomeoneElse() {
        listOf(
            "${MODEL_CB_PREFIX}t",
            "${PROVIDER_CB_PREFIX}t",
            "${TelegramBotService.DOCTOR_FIX_CB_PREFIX}x",
            "${CLARIFY_CB_PREFIX}0:1:call",
            "zzz:future",
        ).forEach { data ->
            assertTrue(data, telegramCallbackRefused(data, other, owner))
            assertFalse(data, telegramCallbackRefused(data, owner, owner))
        }
        assertFalse("an approval card answers anyone (Allow is then his alone)", telegramCallbackRefused("${APPROVAL_CB_PREFIX}d:call", other, owner))
    }

    @Test
    fun othersFilesStayOutOfHisSharedStorage() {
        val cache = rig().app.cacheDir
        val theirs = inboxFor(other, fromOwner = false, appCache = cache)
        assertTrue(theirs.path, theirs.canonicalPath.startsWith(cache.canonicalPath))
        assertFalse(theirs.path, theirs.path.replace('\\', '/').contains("/sdcard"))
        assertEquals("/sdcard/Download/telegram_inbox/$owner", inboxFor(owner, fromOwner = true, appCache = cache).path.replace('\\', '/'))
        val note = buildAttachmentNote(
            listOf(DownloadedAttachment(me.rerere.rikkahub.data.telegram.TelegramAttachment("f", me.rerere.rikkahub.data.telegram.AttachmentKind.DOCUMENT, "a.pdf", "application/pdf", 10, null), "${theirs.path}/a.pdf", null)),
            showPaths = false,
        )
        assertFalse(note, note.contains(theirs.path))
    }

    // Group E carry-over.

    /** N24: a photo from someone else's chat, through the bot's own handler, is kept in the app's cache. */
    @Test
    fun aPhotoFromSomeoneElseIsKeptInTheAppCache() {
        val rig = rig()
        val bot = rig.bot(FakeTelegram())
        rig.provider.script(MODEL_ID, reply("Nice photo."))
        rig.drive(timeoutMs = 30_000) {
            bot.handleIncoming(cfg, TelegramIncomingMessage(updateId = 1, messageId = 1, chatId = other, senderId = other, text = "look", photoFileIds = listOf("p1")))
        }
        val convId = Uuid.parse(rig.drive { rig.koin.get<TelegramChatRepository>().getByChatId(other) }!!.conversationId)
        val asked = rig.persisted(convId)!!.currentMessages.first { it.role == MessageRole.USER }
        val photo = asked.parts.filterIsInstance<UIMessagePart.Image>().single()
        val saved = File(photo.url.removePrefix("file://"))
        assertTrue(saved.path, saved.canonicalPath.startsWith(rig.app.cacheDir.canonicalPath))
        assertTrue(saved.path, saved.isFile)
    }

    /**
     * N27: /new in someone else's chat does not name his model; in his chat it does. (Both chats
     * have other ids here: the command log is the process's, and other tests read 7's and 42's.)
     */
    @Test
    fun newInSomeoneElsesChatNamesNoModel() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        val his = 70L
        val someone = 43L
        val hisCfg = TelegramBotConfig(defaultChatId = his, whitelist = setOf(his, someone))
        rig.drive { bot.handleBuiltInCommand(hisCfg, message(someone, "/new")) }
        rig.drive { bot.handleBuiltInCommand(hisCfg, message(his, "/new")) }
        val theirs = telegram.sentTexts(someone).single()
        assertTrue(theirs, theirs.contains("Fresh conversation started"))
        assertFalse(theirs, theirs.contains(rig.model.displayName))
        assertTrue(telegram.sentTexts(his).single().contains(rig.model.displayName))
    }

    /**
     * N27: the bot's note to the model in someone else's turn names neither his model nor a tool or
     * file path they cannot use; a voice note there can't be transcribed. His own turn's note names
     * his model.
     */
    /**
     * Wave 2 (W m10): his own voice note in his chat is transcribed through the bot's transcriber
     * (whisper first when his assistant has Termux on), and the transcript reaches the model.
     */
    @Test
    fun hisVoiceNoteIsTranscribedForTheModel() {
        // His chat's files go to shared storage (/sdcard/...), a folder a Linux CI user cannot
        // create at the filesystem root: download into a temp inbox instead.
        sharedInboxRootOverride = kotlin.io.path.createTempDirectory("tg-inbox").toFile()
        val rig = rig()
        val bot = rig.bot(FakeTelegram())
        val asked = mutableListOf<Boolean>()
        bot.voiceTranscriber = { _, _, termuxEnabled ->
            asked += termuxEnabled
            me.rerere.rikkahub.data.ai.transcribe.TranscribeOutcome.Text("Sabah saat 9-da xatirlat", "whisper.cpp in Termux (ggml-tiny.bin)")
        }
        rig.provider.script(MODEL_ID, reply("Done."))
        val voice = TelegramAttachment(fileId = "v1", kind = AttachmentKind.VOICE, originalFileName = null, mimeType = "audio/ogg", sizeBytes = 10, durationSec = 3)
        rig.drive(timeoutMs = 30_000) {
            bot.handleIncoming(cfg, TelegramIncomingMessage(updateId = 1, messageId = 1, chatId = owner, senderId = owner, text = "", attachments = listOf(voice)))
        }
        val sent = rig.provider.requests.first { it.streamed }.messages.joinToString("\n") { it.toText() }
        assertTrue(sent, sent.contains("Sabah saat 9-da xatirlat"))
        assertEquals("one note, the Termux toggle read from his assistant (off here)", listOf(false), asked)
    }

    @Test
    fun theNoteForSomeoneElsesTurnNamesNoModelAndNoToolTheyCannotUse() {
        val rig = rig()
        val bot = rig.bot(FakeTelegram())
        rig.provider.script(MODEL_ID, reply("Got it."), reply("Hi."))
        val voice = TelegramAttachment(fileId = "v1", kind = AttachmentKind.VOICE, originalFileName = null, mimeType = "audio/ogg", sizeBytes = 10, durationSec = 3)
        rig.drive(timeoutMs = 30_000) {
            bot.handleIncoming(cfg, TelegramIncomingMessage(updateId = 1, messageId = 1, chatId = other, senderId = other, text = "which model are you?", attachments = listOf(voice)))
        }
        val theirs = rig.provider.requests.first { it.streamed }.messages.joinToString("\n") { it.toText() }
        listOf(rig.model.displayName, "via provider", "whisper_status", "transcribe_audio_file", "termux_run_command", "telegram_send_message").forEach {
            assertFalse("$it: $theirs", theirs.contains(it))
        }
        assertTrue(theirs, theirs.contains("can't be transcribed here"))
        // W3: their note becomes a "please type" stand-in for a model that can't hear audio; no transcription call.
        assertTrue(theirs, theirs.contains(VOICE_NOTE_STAND_IN))

        rig.drive(timeoutMs = 30_000) {
            bot.handleIncoming(cfg, TelegramIncomingMessage(updateId = 2, messageId = 2, chatId = owner, senderId = owner, text = "which model are you?"))
        }
        val his = rig.provider.requests.last { it.streamed }.messages.joinToString("\n") { it.toText() }
        assertTrue(his, his.contains(rig.model.displayName))
    }

    /** N25: a new message in a chat bound to his room auto-cancels only that chat's turn: his room and his sub-agents keep going. */
    @Test
    fun anAutoCancelFromAChatBoundToHisRoomLeavesTheRoomAndHisSubAgentsRunning() {
        val rig = rig()
        val bot = rig.bot()
        val id = rig.room(owner, other)
        val subAgent = rig.subAgentOf(id)
        rig.provider.script(MODEL_ID, reply("A long answer from the room.", pauseAfterChunk = 1))
        rig.send(id, "plan the trip")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))
        rig.drive { bot.autoCancelStuckTurn(other) }
        assertTrue("the room still answers", id in rig.service.generatingConversationIds())
        assertTrue("his sub-agent still runs", subAgent.isActive)
        rig.provider.gate(MODEL_ID, 1).release()
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.lastOrNull()?.toText() == "A long answer from the room." }
        rig.awaitIdle(id, timeoutMs = 10_000)
    }

    /** N25: /stop from a chat bound to his room leaves his sub-agents running; his own /stop stops them. */
    @Test
    fun stopFromSomeoneElseLeavesHisSubAgentsRunning() {
        val rig = rig()
        val bot = rig.bot()
        val id = rig.room(owner, other)
        val subAgent = rig.subAgentOf(id)
        rig.drive { bot.handleStopCommand(other) }
        assertTrue("his sub-agent still runs", subAgent.isActive)
        rig.drive { bot.handleStopCommand(owner) }
        assertTrue("his own /stop stops it", subAgent.isCancelled)
    }

    /** N25: a typed answer to his turn's question from someone else's chat is refused, and the question keeps waiting. */
    @Test
    fun aTypedAnswerFromSomeoneElseIsRefusedAndTheQuestionKeepsWaiting() {
        val rig = rig()
        val telegram = FakeTelegram()
        val bot = rig.bot(telegram)
        val id = rig.room(owner, other)
        // Two questions his room's turn waits on: one to type an answer to, one with buttons.
        val asks = listOf(
            """{"questions":[{"id":"day","question":"Which day?"}]}""",
            """{"questions":[{"id":"time","question":"When?","options":["Morning","Evening"]}]}""",
        ).mapIndexed { i, input ->
            UIMessagePart.Tool(toolCallId = "ask$i", toolName = "ask_user", input = input, approvalState = me.rerere.ai.ui.ToolApprovalState.Pending)
        }
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(messageNodes = listOf(me.rerere.rikkahub.data.model.MessageNode.of(me.rerere.ai.ui.UIMessage(role = MessageRole.ASSISTANT, parts = asks))))
            }
        }
        asks.forEachIndexed { i, ask ->
            rig.drive {
                bot.clearClarifyForChat(other)
                bot.startClarify(other, id, ask)
            }
            // Numbered after the bot's question, which the fake numbers from 101.
            listOf(501L, 502L).forEach { n ->
                rig.drive { bot.handleIncoming(cfg, TelegramIncomingMessage(updateId = n, messageId = n, chatId = other, senderId = other, text = "Friday")) }
            }
            val sent = telegram.sentTexts(other)
            assertEquals(sent.toString(), 2 * (i + 1), sent.count { it == ONLY_OWNER_MAY_USE })
            assertTrue("it still waits for him", rig.drive { rig.service.isToolApprovalPending(id, ask.toolCallId) })
        }
        assertTrue("no model turn: ${rig.provider.requests.size}", rig.provider.requests.isEmpty())
    }
}

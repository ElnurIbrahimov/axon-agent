package me.rerere.rikkahub.web.routes

import android.app.Application
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.engine.okhttp.OkHttpConfig
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.delete
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application as KtorApplication
import io.ktor.sse.ServerSentEvent
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.SplitPositionItem
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.lock.LockedChats
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.room.RoomConfig
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomTaskStore
import me.rerere.rikkahub.room.TeamItem
import me.rerere.rikkahub.room.TeamPhase
import me.rerere.rikkahub.room.TeamTaskState
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.web.WebContract
import me.rerere.rikkahub.web.WebSessions
import me.rerere.rikkahub.web.configureWebApi
import me.rerere.rikkahub.webserver.startWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import io.ktor.client.plugins.sse.SSE as ClientSSE

/**
 * B8c WT5: the real web server (configureWebApi: the sign-in gate, every route, the streams) on the
 * real engine and database. A browser signs in, sends, reads the conversation stream to the end of
 * the reply, and every body it gets has the shape of the WT2 fixtures the web's own tests parse
 * (ids and times vary, the shape may not). This also covers the routes B8a's three server fixes
 * were tested beside. Modelled on WebScopeRoutesTest: each request runs inside rig.drive, so the
 * main looper keeps pumping.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebRealServerTest {

    @get:Rule val temporary = TemporaryFolder()

    private var rig: ChatEngineRig? = null
    private var server: RealServer? = null
    private val rex = Assistant(
        name = "Rex", avatar = Avatar.Emoji("🦖"), systemPrompt = "Rex's private persona", tags = listOf(CREW_MEMBERS_TAG_ID),
    )
    private val vera = Assistant(name = "Vera", tags = listOf(CREW_MEMBERS_TAG_ID))

    @After
    fun tearDown() {
        server?.let { app -> rig?.drive(timeoutMs = 10_000) { app.stop() } }
        rig?.close()
    }

    /**
     * The server the phone runs, on a free port of this machine, and a client that talks to it over a
     * real connection. Ktor's test host stood here before: handing over a stream it sometimes waited
     * for good (about one cold start in ten on a small Linux machine), with the app's side done.
     */
    private class RealServer(module: suspend KtorApplication.() -> Unit) {
        private val server = startWebServer(port = 0, host = "127.0.0.1", module = module)
        private val clients = mutableListOf<HttpClient>()
        private var address = ""
        val client by lazy { createClient {} }

        fun createClient(configure: HttpClientConfig<OkHttpConfig>.() -> Unit): HttpClient = HttpClient(OkHttp) {
            // A stream is quiet between its events.
            engine { config { readTimeout(0, TimeUnit.SECONDS) } }
            defaultRequest { url(address) }
            configure()
        }.also { clients += it }

        suspend fun start() {
            server.startSuspend(wait = false)
            address = "http://127.0.0.1:${server.engine.resolvedConnectors().first().port}"
        }

        suspend fun stop() {
            clients.forEach { it.close() }
            server.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 500)
        }
    }

    private class Setup(val rig: ChatEngineRig, val app: RealServer)

    private fun setUp(): Setup {
        LockedChats.replace(emptySet())
        val rig = ChatEngineRig(configure = { it.copy(webServerAccessPassword = PASSWORD, assistants = it.assistants + rex + vera) })
            .also { rig = it }
        val sessions = WebSessions(temporary.root.resolve(WebSessions.FILE_NAME))
        val app = RealServer {
            configureWebApi(rig.app, rig.service, rig.repo, rig.koin.get(), rig.settings, rig.koin.get(), sessions, rig.koin.get())
        }.also { server = it }
        rig.drive(timeoutMs = 10_000) { app.start() }
        return Setup(rig, app)
    }

    /** One request, with the engine's work run on the rig's main looper meanwhile. */
    private fun Setup.call(block: suspend RealServer.() -> HttpResponse): Pair<HttpStatusCode, JsonElement?> =
        rig.drive(timeoutMs = 20_000) {
            val response = app.block()
            val body = response.bodyAsText()
            response.status to body.takeIf { it.isNotBlank() }?.let { Json.parseToJsonElement(it) }
        }

    private fun Setup.signIn(): String {
        val (status, token) = call {
            client.post("/api/auth/token") {
                contentType(ContentType.Application.Json)
                setBody("""{"password":"$PASSWORD"}""")
            }
        }
        assertEquals(HttpStatusCode.OK, status)
        assertShape(fixture("responses.json", "token"), token)
        return token!!.jsonObject["token"]!!.jsonPrimitive.content
    }

    private fun fixture(file: String, key: String? = null): JsonElement =
        WebContract.read(file).let { if (key == null) it else it.jsonObject.getValue(key) }

    private fun assertShape(fixture: JsonElement, live: JsonElement?) {
        assertNull(live.toString(), WebContract.shapeDifference(fixture, live!!))
    }

    @Test
    fun `a browser signs in, sends, and reads the reply off the stream, every body in the fixtures' shape`() {
        val s = setUp()
        // The reply pauses after its first chunk: the stream then has a moment where only the reply's
        // node changes, which goes out as a node update. A turn faster than the stream's 100 ms throttle
        // could otherwise arrive whole, in one snapshot.
        s.rig.provider.script(MODEL_ID, reply("Hello from the phone.", pauseAfterChunk = 1))

        val (refused, _) = s.call { client.get("/api/conversations") }
        assertEquals("signed out, the API is shut", HttpStatusCode.Unauthorized, refused)
        val token = s.signIn()

        val chat = Uuid.random()
        val client = s.app.createClient { install(ClientSSE) }
        val events = mutableListOf<ServerSentEvent>()
        var accepted: Pair<HttpStatusCode, JsonElement?>? = null
        s.rig.drive(timeoutMs = 40_000) {
            coroutineScope {
                val opened = CompletableDeferred<Unit>()
                val reading = async {
                    withTimeout(35.seconds) {
                        client.sse("/api/conversations/$chat/stream", request = { header(HttpHeaders.Authorization, "Bearer $token") }) {
                            var replied = false
                            incoming.first { event ->
                                val data = event.data ?: return@first false
                                events += event
                                opened.complete(Unit)
                                if ("Hello from the phone." in data) replied = true
                                val json = Json.parseToJsonElement(data).jsonObject
                                val generating = (json["conversation"]?.jsonObject ?: json)["isGenerating"]?.jsonPrimitive?.boolean
                                replied && generating == false
                            }
                        }
                    }
                }
                opened.await()
                val response = s.app.client.post("/api/conversations/$chat/messages") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"parts":[{"type":"text","text":"hi"}]}""")
                }
                accepted = response.status to Json.parseToJsonElement(response.bodyAsText())
                val gate = s.rig.provider.gate(MODEL_ID, 1)
                gate.reached.await()
                // Several throttle periods with the reply paused, then it goes on to the end.
                delay(500)
                gate.release()
                reading.await()
            }
        }
        assertEquals(HttpStatusCode.Accepted, accepted!!.first)
        assertShape(fixture("responses.json", "accepted"), accepted!!.second)

        assertEquals("a fresh snapshot first", "snapshot", events.first().event)
        assertTrue("then the reply streams in as node updates", events.any { it.event == "node_update" })
        events.forEach { event ->
            val live = Json.parseToJsonElement(event.data!!)
            // B8a W1: each event's SSE id is its seq.
            if (event.event != "error") assertEquals(live.jsonObject["seq"]!!.jsonPrimitive.content, event.id)
            when (event.event) {
                "snapshot" -> {
                    assertShape(fixture("events.json", "snapshot"), live)
                    assertShape(fixture("conversation.json"), live.jsonObject["conversation"])
                }
                "node_update" -> assertShape(fixture("events.json", "node_update"), live)
                "error" -> assertShape(fixture("events.json", "error"), live)
                else -> throw AssertionError("unknown event ${event.event}")
            }
        }

        // Saved by the engine's own writer, off the stream's thread.
        s.rig.awaitIdle(chat, timeoutMs = 10_000)
        s.rig.awaitValue(what = { "the reply was never saved" }) {
            s.rig.persisted(chat)?.takeIf { saved -> saved.currentMessages.any { it.role == MessageRole.ASSISTANT } }
        }
        val bearer = "Bearer $token"
        val (_, detail) = s.call { client.get("/api/conversations/$chat") { header(HttpHeaders.Authorization, bearer) } }
        assertShape(fixture("conversation.json"), detail)
        val last = detail!!.jsonObject["messages"]!!.jsonArray.last().jsonObject["messages"]!!.jsonArray.last().jsonObject
        assertEquals("ASSISTANT", last["role"]!!.jsonPrimitive.content)

        val (_, paged) = s.call { client.get("/api/conversations/paged?offset=0&limit=30&folderId=none") { header(HttpHeaders.Authorization, bearer) } }
        assertShape(fixture("lists.json", "paged"), paged)
        assertTrue(paged!!.jsonObject["items"]!!.jsonArray.any { it.jsonObject["id"]!!.jsonPrimitive.content == chat.toString() })

        val (made, _) = s.call {
            client.post("/api/folders") {
                header(HttpHeaders.Authorization, bearer)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Trips"}""")
            }
        }
        assertEquals(HttpStatusCode.Created, made)
        val (_, folders) = s.call { client.get("/api/folders") { header(HttpHeaders.Authorization, bearer) } }
        assertShape(fixture("lists.json", "folders"), folders)
        assertEquals(listOf("Trips"), folders!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })

        // B8a W4: an edit of a reply is a correction: saved, and nothing is generated again.
        val replyId = last["id"]!!.jsonPrimitive.content
        val asked = s.rig.provider.requests.size
        val (edited, editBody) = s.call {
            client.post("/api/conversations/$chat/messages/$replyId/edit") {
                header(HttpHeaders.Authorization, bearer)
                contentType(ContentType.Application.Json)
                setBody("""{"parts":[{"type":"text","text":"Edited reply."}]}""")
            }
        }
        assertEquals(HttpStatusCode.Accepted, edited)
        assertShape(fixture("responses.json", "accepted"), editBody)
        s.rig.awaitValue(what = { "the edit was never saved" }) {
            s.rig.persisted(chat)?.takeIf { saved -> saved.currentMessages.last().toText() == "Edited reply." }
        }
        s.rig.awaitIdle(chat)
        assertEquals("no new reply was asked for", asked, s.rig.provider.requests.size)
        assertEquals(MessageRole.ASSISTANT, s.rig.persisted(chat)!!.currentMessages.last().role)

        val (gone, missing) = s.call { client.get("/api/conversations/${Uuid.random()}") { header(HttpHeaders.Authorization, bearer) } }
        assertEquals(HttpStatusCode.NotFound, gone)
        assertShape(fixture("responses.json", "error"), missing)
        assertTrue(s.rig.uncaught.toString(), s.rig.uncaught.isEmpty())
    }

    private class Crew(val s: Setup, val lead: Uuid, val chat: Conversation, val oneToOne: Uuid, val bearer: String)

    /** A crew chat (the phone's lead, Rex and Vera) and a 1:1 chat, and a browser signed in. */
    private fun crewSetUp(): Crew {
        val s = setUp()
        val lead = s.rig.settings.settingsFlow.value.assistantId
        val chat = Conversation(
            assistantId = lead, title = "Weekend plans",
            messageNodes = listOf(
                MessageNode.of(UIMessage.user("@Rex where should we go?")),
                MessageNode.of(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Gabala.")), speakerId = rex.id)),
            ),
            participants = listOf(rex.id, vera.id), roomHostId = lead, roomMode = RoomMode.MENTION,
            createAt = Instant.now(), updateAt = Instant.now(),
        )
        s.rig.drive { s.rig.repo.insertConversation(chat) }
        val oneToOne = s.rig.newChat(history = listOf(UIMessage.user("hi"), UIMessage.assistant("hello")))
        return Crew(s, lead, chat, oneToOne, "Bearer ${s.signIn()}")
    }

    private fun Crew.get(path: String) = s.call { client.get(path) { header(HttpHeaders.Authorization, bearer) } }

    private fun Crew.send(chat: Any, body: String) = s.call {
        client.post("/api/conversations/$chat/messages") {
            header(HttpHeaders.Authorization, bearer)
            contentType(ContentType.Application.Json)
            setBody(body)
        }
    }

    /** The first event named [name] on [path]'s stream. */
    private fun Crew.firstEvent(path: String, name: String): ServerSentEvent {
        val client = s.app.createClient { install(ClientSSE) }
        return s.rig.drive(timeoutMs = 20_000) {
            withTimeout(15.seconds) {
                var event: ServerSentEvent? = null
                client.sse(path, request = { header(HttpHeaders.Authorization, bearer) }) {
                    event = incoming.first { it.event == name }
                }
                event!!
            }
        }
    }

    @Test
    fun `crew chats are listed across assistants, in the fixtures' shape`() {
        val c = crewSetUp()
        val (_, crew) = c.get("/api/conversations/crew")
        assertShape(fixture("lists.json", "crew"), crew)
        assertEquals(listOf(c.chat.id.toString()), crew!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertTrue(crew.jsonArray.single().jsonObject["isCrew"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `a crew chat leaves the unfiled list, as the phone's side panel lists it apart`() {
        val c = crewSetUp()
        val (_, unfiled) = c.get("/api/conversations/paged?offset=0&limit=30&folderId=none")
        val ids = unfiled!!.jsonObject["items"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertTrue("a 1:1 chat stays in the list", c.oneToOne.toString() in ids)
        assertFalse("a crew chat has its own section", c.chat.id.toString() in ids)
        // A crew member is a hidden assistant: no chat moves to one.
        val (moved, _) = c.s.call {
            client.post("/api/conversations/${c.oneToOne}/move") {
                header(HttpHeaders.Authorization, c.bearer)
                contentType(ContentType.Application.Json)
                setBody("""{"assistantId":"${rex.id}"}""")
            }
        }
        assertEquals(HttpStatusCode.BadRequest, moved)
    }

    @Test
    fun `a crew chat is read with its members' faces, and never a member's prompt`() {
        val c = crewSetUp()
        val (_, detail) = c.get("/api/conversations/${c.chat.id}")
        assertShape(fixture("crew-chat.json"), detail)
        val members = detail!!.jsonObject["crew"]!!.jsonObject["members"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf(c.lead, rex.id, vera.id).map { it.toString() }, members.map { it["id"]!!.jsonPrimitive.content })
        assertEquals("🦖", members[1]["emoji"]!!.jsonPrimitive.content)
        assertFalse(detail.toString().contains("Rex's private persona"))
    }

    @Test
    fun `the crew chat's stream carries its crew`() {
        val c = crewSetUp()
        val snapshot = Json.parseToJsonElement(c.firstEvent("/api/conversations/${c.chat.id}/stream", "snapshot").data!!)
        assertShape(fixture("events.json", "snapshot"), snapshot)
        val crew = snapshot.jsonObject["conversation"]!!.jsonObject["crew"]!!.jsonObject
        assertEquals(
            listOf(c.lead, rex.id, vera.id).map { it.toString() },
            crew["members"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content },
        )
    }

    /** The first two events named [name] on [path]'s stream, [between] run once the first came. */
    private fun Crew.twoEvents(path: String, name: String, between: suspend () -> Unit): List<ServerSentEvent> {
        val client = s.app.createClient { install(ClientSSE) }
        return s.rig.drive(timeoutMs = 25_000) {
            withTimeout(20.seconds) {
                val seen = mutableListOf<ServerSentEvent>()
                client.sse(path, request = { header(HttpHeaders.Authorization, bearer) }) {
                    incoming.first { event ->
                        if (event.event == name) {
                            seen += event
                            if (seen.size == 1) between()
                        }
                        seen.size == 2
                    }
                }
                seen
            }
        }
    }

    @Test
    fun `the events stream says when crew chats change, and keeps members' prompts out`() {
        val c = crewSetUp()
        // Locking a crew chat writes no row: the section must still hear of it.
        val invalidates = c.twoEvents("/api/events", "crew_list_invalidate") {
            c.s.rig.settings.update { it.copy(lockedChatIds = it.lockedChatIds + c.chat.id.toString()) }
        }
        invalidates.forEach { assertShape(fixture("lists.json", "crewInvalidate"), Json.parseToJsonElement(it.data!!)) }
        val settings = c.firstEvent("/api/events", "settings").data!!
        assertFalse("a crew member's prompt never reaches the browser", settings.contains("Rex's private persona"))
        val face = Json.parseToJsonElement(settings).jsonObject["assistants"]!!.jsonArray
            .map { it.jsonObject }.single { it["id"]!!.jsonPrimitive.content == rex.id.toString() }
        assertEquals("Rex", face["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a whisper goes to a member of the crew chat, and nowhere else`() {
        val c = crewSetUp()
        val (stranger, _) = c.send(c.chat.id, """{"parts":[{"type":"text","text":"psst"}],"replyTo":"${Uuid.random()}","whisper":true}""")
        assertEquals("someone not in the chat", HttpStatusCode.BadRequest, stranger)
        val (alone, _) = c.send(c.oneToOne, """{"parts":[{"type":"text","text":"psst"}],"replyTo":"${c.lead}","whisper":true}""")
        assertEquals("a 1:1 chat has nobody to whisper to", HttpStatusCode.BadRequest, alone)
        val (nobody, _) = c.send(c.chat.id, """{"parts":[{"type":"text","text":"psst"}],"whisper":true}""")
        assertEquals("a whisper to nobody is refused, not sent to everyone", HttpStatusCode.BadRequest, nobody)

        c.s.rig.provider.script(MODEL_ID, reply("Only for you."), reply("Only for you."))
        val (sent, body) = c.send(c.chat.id, """{"parts":[{"type":"text","text":"Rex, just you"}],"replyTo":"${rex.id}","whisper":true}""")
        assertEquals(HttpStatusCode.Accepted, sent)
        assertShape(fixture("responses.json", "accepted"), body)
        c.s.rig.awaitState(c.chat.id, timeoutMs = 20_000) { conversation ->
            conversation.currentMessages.any { message ->
                message.role == MessageRole.USER && message.annotations.any {
                    it is UIMessageAnnotation.RoomTurn && it.reason == "whisper" && it.addressedBy == rex.id.toString()
                }
            }
        }
        val after = c.s.rig.awaitIdle(c.chat.id, timeoutMs = 30_000)
        assertTrue("Vera never answered a whisper to Rex", after.currentMessages.none { it.role == MessageRole.ASSISTANT && it.speakerId == vera.id })
    }

    @Test
    fun `Hear Vera out is tagged so she makes her case first`() {
        val c = crewSetUp()
        c.s.rig.provider.script(MODEL_ID, reply("My case."), reply("Fair."), reply("Fair."), reply("Fair."))
        val (sent, _) = c.send(c.chat.id, """{"parts":[{"type":"text","text":"Hear Vera out"}],"replyTo":"${vera.id}","hearOut":true}""")
        assertEquals(HttpStatusCode.Accepted, sent)
        c.s.rig.awaitState(c.chat.id, timeoutMs = 20_000) { conversation ->
            conversation.currentMessages.any { message ->
                message.role == MessageRole.USER && message.annotations.any {
                    it is UIMessageAnnotation.RoomTurn && it.reason == "hear_out" && it.addressedBy == vera.id.toString()
                }
            }
        }
        c.s.rig.awaitIdle(c.chat.id, timeoutMs = 30_000)
    }

    /** A crew chat whose crew task runs, with two items on its board. */
    private fun Crew.withTask(): Pair<Conversation, List<String>> {
        val store = s.rig.koin.get<RoomTaskStore>()
        val chatId = Uuid.random()
        val rows = s.rig.drive {
            listOf(store.add(chatId.toString(), "Find flights")!!, store.add(chatId.toString(), "Book it")!!)
        }
        val task = TeamTaskState(
            id = "task-1", goal = "Plan the trip", lead = lead.toString(), phase = TeamPhase.RUNNING, helpers = true,
            items = linkedMapOf(
                rows[0] to TeamItem(assignee = rex.id.toString(), kind = TeamItem.KIND_READ),
                rows[1] to TeamItem(assignee = lead.toString(), kind = TeamItem.KIND_ACT),
            ),
        )
        val withTask = chat.copy(id = chatId, title = "Trip task", roomConfig = RoomConfig(kind = RoomKind.WORK, teamTask = task))
        s.rig.drive { s.rig.repo.insertConversation(withTask) }
        return withTask to rows
    }

    private fun JsonElement.taskItems() = jsonObject["crew"]!!.jsonObject["task"]!!.jsonObject["items"]!!.jsonArray.map { it.jsonObject }

    @Test
    fun `a crew task's card is live, its board read when it changes, not per chunk`() {
        val c = crewSetUp()
        val (taskChat, rows) = c.withTask()
        val (_, detail) = c.get("/api/conversations/${taskChat.id}")
        assertShape(fixture("crew-chat.json"), detail)
        assertShape(fixture("conversation.json").jsonObject["crew"]!!.jsonObject["task"]!!, detail!!.jsonObject["crew"]!!.jsonObject["task"])
        assertEquals(listOf("Find flights", "Book it"), detail.taskItems().map { it["title"]!!.jsonPrimitive.content })

        // A helper claims an item: a board change only, with no message. The stream still sends it.
        val store = c.s.rig.koin.get<RoomTaskStore>()
        val client = c.s.app.createClient { install(ClientSSE) }
        val statuses = mutableListOf<List<String>>()
        c.s.rig.drive(timeoutMs = 25_000) {
            withTimeout(20.seconds) {
                client.sse("/api/conversations/${taskChat.id}/stream", request = { header(HttpHeaders.Authorization, c.bearer) }) {
                    incoming.first { event ->
                        if (event.event != "snapshot") return@first false
                        val items = Json.parseToJsonElement(event.data!!).jsonObject["conversation"]!!.taskItems()
                        statuses += items.map { it["status"]!!.jsonPrimitive.content }
                        if (statuses.size == 1) store.claimForRun(rows[0], rex.id.toString(), "run-1")
                        items.first()["runId"]?.jsonPrimitive?.contentOrNull == "run-1"
                    }
                }
            }
        }
        assertEquals(listOf("open", "open"), statuses.first())
        assertEquals(listOf("claimed", "open"), statuses.last())
    }

    @Test
    fun `End task ends the chat's crew task, as the card's End does`() {
        val c = crewSetUp()
        val (taskChat, _) = c.withTask()
        val end = { c.s.call { client.post("/api/conversations/${taskChat.id}/crew-task/end") { header(HttpHeaders.Authorization, c.bearer) } } }
        val (ended, body) = end()
        assertEquals(HttpStatusCode.OK, ended)
        assertShape(fixture("responses.json", "ended"), body)
        c.s.rig.awaitState(taskChat.id, timeoutMs = 10_000) { it.roomConfig.teamTask?.active != true }
        val (again, refused) = end()
        assertEquals(HttpStatusCode.Conflict, again)
        assertShape(fixture("responses.json", "noCrewTask"), refused)

        c.s.rig.drive { c.s.rig.service.updateConversationState(c.oneToOne) { it.copy(isEphemeral = true) } }
        val (incognito, _) = c.s.call { client.post("/api/conversations/${c.oneToOne}/crew-task/end") { header(HttpHeaders.Authorization, c.bearer) } }
        assertEquals("an incognito chat is not found", HttpStatusCode.NotFound, incognito)
    }

    @Test
    fun `a split card's answer closes the card on the phone too`() {
        val c = crewSetUp()
        val rexSaid = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Train")), speakerId = rex.id)
        val split = UIMessage(
            role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Fly")), speakerId = vera.id,
            annotations = listOf(
                UIMessageAnnotation.RoomSplit(
                    positions = listOf(
                        SplitPositionItem(rex.id.toString(), "Train", rexSaid.id.toString()),
                        SplitPositionItem(vera.id.toString(), "Fly", Uuid.random().toString()),
                    ),
                ),
            ),
        )
        val chat = c.chat.copy(id = Uuid.random(), messageNodes = c.chat.messageNodes + listOf(MessageNode.of(rexSaid), MessageNode.of(split)))
        c.s.rig.drive { c.s.rig.repo.insertConversation(chat) }
        fun answer(body: String) = c.s.call {
            client.post("/api/conversations/${chat.id}/split") {
                header(HttpHeaders.Authorization, c.bearer)
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }
        assertEquals(HttpStatusCode.BadRequest, answer("""{"messageId":"${split.id}","decided":"${Uuid.random()}"}""").first)
        assertEquals(HttpStatusCode.NotFound, answer("""{"messageId":"${rexSaid.id}","decided":"settle"}""").first)
        val (status, body) = answer("""{"messageId":"${split.id}","decided":"${rex.id}"}""")
        assertEquals(HttpStatusCode.OK, status)
        assertShape(fixture("responses.json", "updated"), body)
        val saved = c.s.rig.awaitValue(what = { "the answer was never saved" }) {
            c.s.rig.persisted(chat.id)?.currentMessages?.last()?.annotations
                ?.filterIsInstance<UIMessageAnnotation.RoomSplit>()?.singleOrNull()?.decided
        }
        assertEquals(rex.id.toString(), saved)
    }

    @Test
    fun `a locked or incognito chat is not found on the crew routes`() {
        // B8c deferred 6: both crew routes refuse a locked chat, and /split an incognito one, as every
        // per-chat route does. Each chat has a split card and no task, so a missed check answers
        // 200 (split) or 409 (end), not 404.
        val c = crewSetUp()
        fun splitChat(incognito: Boolean = false): Pair<Conversation, UIMessage> {
            val rexSaid = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Train")), speakerId = rex.id)
            val split = UIMessage(
                role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Fly")), speakerId = vera.id,
                annotations = listOf(
                    UIMessageAnnotation.RoomSplit(
                        positions = listOf(
                            SplitPositionItem(rex.id.toString(), "Train", rexSaid.id.toString()),
                            SplitPositionItem(vera.id.toString(), "Fly", Uuid.random().toString()),
                        ),
                    ),
                ),
            )
            // Fresh nodes: copying another chat's would move its rows (message_node is keyed by id).
            val chat = c.chat.copy(
                id = Uuid.random(),
                messageNodes = listOf(MessageNode.of(UIMessage.user("@Rex where to?")), MessageNode.of(rexSaid), MessageNode.of(split)),
                isEphemeral = incognito,
            )
            c.s.rig.drive { c.s.rig.repo.insertConversation(chat) }
            return chat to split
        }
        fun answer(chat: Conversation, split: UIMessage) = c.s.call {
            client.post("/api/conversations/${chat.id}/split") {
                header(HttpHeaders.Authorization, c.bearer)
                contentType(ContentType.Application.Json)
                setBody("""{"messageId":"${split.id}","decided":"settle"}""")
            }
        }.first
        fun end(chat: Conversation) = c.s.call {
            client.post("/api/conversations/${chat.id}/crew-task/end") { header(HttpHeaders.Authorization, c.bearer) }
        }.first

        val (locked, lockedSplit) = splitChat()
        c.s.rig.drive { c.s.rig.settings.update { it.copy(lockedChatIds = it.lockedChatIds + locked.id.toString()) } }
        assertEquals("a locked chat's split", HttpStatusCode.NotFound, answer(locked, lockedSplit))
        assertEquals("a locked chat's End task", HttpStatusCode.NotFound, end(locked))

        val (incognito, incognitoSplit) = splitChat(incognito = true)
        assertEquals("an incognito chat's split", HttpStatusCode.NotFound, answer(incognito, incognitoSplit))

        val (open, openSplit) = splitChat()
        assertEquals("the same answer on an open chat", HttpStatusCode.OK, answer(open, openSplit))
        assertEquals("End task with no task on an open chat", HttpStatusCode.Conflict, end(open))
    }

    @Test
    fun `a browser takes back its own fresh upload without a phone tap, another browser cannot`() {
        val s = setUp()
        val mine = "Bearer ${s.signIn()}"
        val theirs = "Bearer ${s.signIn()}"
        val (uploaded, files) = s.call {
            client.post("/api/files/upload") {
                header(HttpHeaders.Authorization, mine)
                setBody(
                    MultiPartFormDataContent(
                        formData {
                            append(
                                "files",
                                "a draft note".toByteArray(),
                                Headers.build {
                                    append(HttpHeaders.ContentType, "text/plain")
                                    append(HttpHeaders.ContentDisposition, "filename=\"note.txt\"")
                                },
                            )
                        },
                    ),
                )
            }
        }
        assertEquals(HttpStatusCode.Created, uploaded)
        assertShape(fixture("responses.json", "upload"), files)
        val id = files!!.jsonObject["files"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content

        val (asked, confirmation) = s.call { client.delete("/api/files/$id") { header(HttpHeaders.Authorization, theirs) } }
        assertEquals("another browser's delete waits for the phone", 428, asked.value)
        assertShape(fixture("responses.json", "deviceConfirmation"), confirmation)

        val (deleted, body) = s.call { client.delete("/api/files/$id") { header(HttpHeaders.Authorization, mine) } }
        assertEquals("B8a W6: its own fresh draft goes at once", HttpStatusCode.OK, deleted)
        assertShape(fixture("responses.json", "deleted"), body)
        assertNull(s.rig.drive { s.rig.koin.get<FilesManager>().get(id.toLong()) })
    }

    private companion object {
        const val PASSWORD = "rig-pass"
    }
}

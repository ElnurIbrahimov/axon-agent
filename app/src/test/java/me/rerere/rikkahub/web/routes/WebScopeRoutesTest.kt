package me.rerere.rikkahub.web.routes

import android.app.Application
import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.testing.TestApplication
import io.ktor.sse.ServerSentEvent
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.lock.LockedChats
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.WebSessions
import me.rerere.rikkahub.web.WebStreamGuard
import me.rerere.rikkahub.web.webApiErrorResponses
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import io.ktor.client.plugins.sse.SSE as ClientSSE

/**
 * B8b review 9: the real routes, on the real engine and database, read the assistant the browser
 * picked: the chat list, message search, folders (listed and created) and the events stream. (This
 * is the coverage the text pin on the search route stood for, for every scoped route.) An incognito
 * chat is absent from the new per-chat routes too.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebScopeRoutesTest {

    @get:Rule val temporary = TemporaryFolder()

    private var rig: ChatEngineRig? = null
    private var server: TestApplication? = null
    private val browsers = Assistant(name = "Browser's pick")

    @After
    fun tearDown() {
        server?.let { app -> rig?.drive(timeoutMs = 10_000) { app.stop() } }
        rig?.close()
    }

    private class Setup(val rig: ChatEngineRig, val app: TestApplication, val phoneChat: Uuid, val browserChat: Uuid, val phones: Uuid)

    /** A chat that says "blue" under each assistant, and a folder under each. */
    private fun setUp(): Setup {
        LockedChats.replace(emptySet())
        val rig = ChatEngineRig(configure = { it.copy(assistants = it.assistants + browsers) }).also { rig = it }
        val phones = rig.settings.settingsFlow.value.assistantId
        val folders = rig.koin.get<FolderRepository>()
        val phoneChat = rig.newChat(history = listOf(UIMessage.user("blue sky"), UIMessage.assistant("ok")))
        val browserChat = Uuid.random()
        rig.drive {
            rig.service.initializeConversation(browserChat, newChatAssistantId = browsers.id)
            val live = rig.service.getConversationFlow(browserChat).value
            rig.service.saveConversation(
                browserChat,
                live.copy(messageNodes = listOf(UIMessage.user("blue sea"), UIMessage.assistant("ok")).map { MessageNode.of(it) }),
            )
            folders.createFolder(phones, "Phone's folder")
            folders.createFolder(browsers.id, "Browser's folder")
        }
        val sessions = WebSessions(temporary.root.resolve(WebSessions.FILE_NAME))
        val guard = WebStreamGuard(temporary.root, sessions) { "" }
        val app = TestApplication {
            application {
                install(ContentNegotiation) { json(JsonInstant) }
                install(SSE)
                install(StatusPages) { webApiErrorResponses() }
                routing {
                    route("/api") {
                        conversationRoutes(rig.service, rig.repo, folders, rig.settings, rig.app, guard, rig.koin.get())
                        folderRoutes(rig.service, folders, rig.settings)
                        eventsRoutes(rig.service, rig.repo, folders, rig.settings, guard)
                    }
                }
            }
        }.also { server = it }
        rig.drive(timeoutMs = 10_000) { app.start() }
        return Setup(rig, app, phoneChat, browserChat, phones)
    }

    /** One request, with the engine's database work run on the rig's main looper meanwhile. */
    private fun Setup.call(block: suspend TestApplication.() -> HttpResponse): Pair<HttpStatusCode, JsonElement?> =
        rig.drive(timeoutMs = 20_000) {
            val response = app.block()
            val body = response.bodyAsText()
            response.status to body.takeIf { it.isNotBlank() }?.let { Json.parseToJsonElement(it) }
        }

    private fun JsonElement?.ids(key: String): Set<String> =
        this!!.jsonArray.map { it.jsonObject[key]!!.jsonPrimitive.content }.toSet()

    @Test
    fun `the chat list follows the browser's pick, or the phone's when it names none`() {
        val s = setUp()
        val (_, picked) = s.call { client.get("/api/conversations/paged?offset=0&limit=30&folderId=none&assistantId=${browsers.id}") }
        assertEquals(setOf(s.browserChat.toString()), picked!!.jsonObject["items"].ids("id"))
        val (_, plain) = s.call { client.get("/api/conversations?assistantId=${browsers.id}") }
        assertEquals(setOf(s.browserChat.toString()), plain.ids("id"))
        val (_, phones) = s.call { client.get("/api/conversations/paged?offset=0&limit=30&folderId=none") }
        assertEquals(setOf(s.phoneChat.toString()), phones!!.jsonObject["items"].ids("id"))
        val (refused, _) = s.call { client.get("/api/conversations/paged?assistantId=${Uuid.random()}") }
        assertEquals(HttpStatusCode.BadRequest, refused)
    }

    @Test
    fun `message search looks in the browser's assistant only`() {
        val s = setUp()
        val (_, found) = s.call { client.get("/api/conversations/search?query=blue&assistantId=${browsers.id}") }
        assertEquals(setOf(s.browserChat.toString()), found.ids("conversationId"))
        val (_, phones) = s.call { client.get("/api/conversations/search?query=blue") }
        assertEquals(setOf(s.phoneChat.toString()), phones.ids("conversationId"))
    }

    @Test
    fun `folders are listed and made under the browser's assistant`() {
        val s = setUp()
        val (_, listed) = s.call { client.get("/api/folders?assistantId=${browsers.id}") }
        assertEquals(setOf("Browser's folder"), listed.ids("name"))
        val (created, _) = s.call {
            client.post("/api/folders") {
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Work","assistantId":"${browsers.id}"}""")
            }
        }
        assertEquals(HttpStatusCode.Created, created)
        val names = s.rig.drive { s.rig.koin.get<FolderRepository>().getFoldersOfAssistant(browsers.id).first().map { it.name }.toSet() }
        assertEquals(setOf("Browser's folder", "Work"), names)
    }

    @Test
    fun `the events stream sends the browser's assistant's folders and list`() {
        val s = setUp()
        val client = s.app.createClient { install(ClientSSE) }
        val folders: ServerSentEvent = s.rig.drive(timeoutMs = 20_000) {
            withTimeout(15.seconds) {
                var event: ServerSentEvent? = null
                client.sse("/api/events?assistantId=${browsers.id}") {
                    event = incoming.first { it.event == "folders" }
                }
                event!!
            }
        }
        val payload = Json.parseToJsonElement(folders.data!!).jsonObject
        assertEquals(browsers.id.toString(), payload["assistantId"]!!.jsonPrimitive.content)
        assertEquals(setOf("Browser's folder"), payload["folders"].ids("name"))
    }

    @Test
    fun `an incognito chat is not found by the browser's steer, model or star`() {
        val s = setUp()
        s.rig.drive { s.rig.service.updateConversationState(s.phoneChat) { it.copy(isEphemeral = true) } }
        val node = s.rig.service.getConversationFlow(s.phoneChat).value.messageNodes.last().id
        val json = ContentType.Application.Json
        val (steer, _) = s.call { client.post("/api/conversations/${s.phoneChat}/steer") { contentType(json); setBody("""{"text":"hi"}""") } }
        val (model, _) = s.call {
            client.post("/api/conversations/${s.phoneChat}/model") { contentType(json); setBody("""{"modelId":"${s.rig.model.id}"}""") }
        }
        val (star, _) = s.call {
            client.post("/api/conversations/${s.phoneChat}/nodes/$node/favorite") { contentType(json); setBody("""{"favorite":true}""") }
        }
        assertEquals(listOf(HttpStatusCode.NotFound, HttpStatusCode.NotFound, HttpStatusCode.NotFound), listOf(steer, model, star))
    }

    @Test
    fun `a helper's log chat takes no message from the browser`() {
        // B9b fix round 4, M-3: the app shows a helper's chat read-only; a send from the browser ran as
        // an ordinary turn of the assistant it ran as, on the helper's model, with that one's headers.
        val s = setUp()
        s.rig.provider.script(MODEL_ID, reply("ok"))
        val log = s.rig.newChat(history = listOf(UIMessage.user("look it up"), UIMessage.assistant("found it")))
        s.rig.drive { s.rig.service.saveConversation(log, s.rig.service.getConversationFlow(log).value.copy(title = "[Sub-agent] Scout")) }

        val (sent, _) = s.call {
            client.post("/api/conversations/$log/messages") {
                contentType(ContentType.Application.Json)
                setBody("""{"parts":[{"type":"text","text":"and the hotel"}]}""")
            }
        }

        assertEquals(HttpStatusCode.Conflict, sent)
        assertEquals("nothing was sent", 2, s.rig.service.getConversationFlow(log).value.currentMessages.size)
    }
}

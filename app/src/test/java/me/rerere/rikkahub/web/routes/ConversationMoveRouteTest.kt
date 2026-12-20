package me.rerere.rikkahub.web.routes

import android.app.Application
import io.ktor.client.request.post
import io.ktor.client.request.setBody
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
import kotlin.uuid.Uuid
import me.rerere.ai.ui.SentContext
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.lock.LockedChats
import me.rerere.rikkahub.data.model.Assistant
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The browser's "move to another assistant", on the real route, engine and database: the moved chat
 * keeps none of the old assistant's context blocks (UIMessage.sentContext), so its next turn sends
 * the new assistant's context and none of the old. While a turn runs in the chat the move is
 * refused: the turn would write the old blocks back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ConversationMoveRouteTest {

    @get:Rule val temporary = TemporaryFolder()

    private var rig: ChatEngineRig? = null
    private var server: TestApplication? = null
    private val work = Assistant(name = "Work")
    // No memory ids: a turn's deleted-memory check (FX4) must not be what clears it here.
    private val block = SentContext(text = "Standing notes of the old assistant", base = true)

    @After
    fun tearDown() {
        server?.let { app -> rig?.drive(timeoutMs = 10_000) { app.stop() } }
        rig?.close()
    }

    private class Setup(val rig: ChatEngineRig, val app: TestApplication, val chat: Uuid)

    /** A chat whose first message carries the old assistant's block, and the real routes. */
    private fun setUp(): Setup {
        LockedChats.replace(emptySet())
        val rig = ChatEngineRig(configure = { it.copy(assistants = it.assistants + work) }).also { rig = it }
        val chat = rig.newChat(history = listOf(UIMessage.user("first question").copy(sentContext = block), UIMessage.assistant("an answer")))
        val folders = rig.koin.get<FolderRepository>()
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
                    }
                }
            }
        }.also { server = it }
        rig.drive(timeoutMs = 10_000) { app.start() }
        return Setup(rig, app, chat)
    }

    /** POST move to [work]: the status and the body. */
    private fun Setup.move(): Pair<HttpStatusCode, String> = rig.drive(timeoutMs = 20_000) {
        val response = app.client.post("/api/conversations/$chat/move") {
            contentType(ContentType.Application.Json)
            setBody("""{"assistantId":"${work.id}"}""")
        }
        response.status to response.bodyAsText()
    }

    private fun me.rerere.rikkahub.data.model.Conversation.firstQuestion() = currentMessages.first { it.toText() == "first question" }

    @Test
    fun `a chat moved from the browser keeps none of the old assistant's context blocks`() {
        val s = setUp()

        val (status, _) = s.move()

        assertEquals(HttpStatusCode.OK, status)
        for (chat in listOf(s.rig.service.getConversationFlow(s.chat).value, s.rig.persisted(s.chat)!!)) {
            assertEquals(work.id, chat.assistantId)
            assertNull("the old assistant's block is gone", chat.firstQuestion().sentContext)
        }
    }

    @Test
    fun `a chat cannot move while a turn runs in it`() {
        val s = setUp()
        val phones = s.rig.settings.settingsFlow.value.assistantId
        s.rig.provider.script(MODEL_ID, reply("Hello world", pauseAfterChunk = 1))
        s.rig.send(s.chat, "second question")
        val gate = s.rig.provider.gate(MODEL_ID, 1)
        s.rig.awaitGate(gate)

        val (refused, body) = s.move()

        assertEquals(HttpStatusCode.Conflict, refused)
        assertTrue(body, body.contains("generation_in_progress"))
        val live = s.rig.service.getConversationFlow(s.chat).value
        assertEquals("the chat stays where it was", phones, live.assistantId)
        assertEquals("and keeps its block", block, live.firstQuestion().sentContext)

        // Once the turn ended the move goes through.
        gate.release()
        s.rig.awaitIdle(s.chat)
        val (moved, _) = s.move()
        assertEquals(HttpStatusCode.OK, moved)
        val after = s.rig.persisted(s.chat)!!
        assertEquals(work.id, after.assistantId)
        assertFalse("no message keeps a block", after.currentMessages.any { it.sentContext != null })
    }
}

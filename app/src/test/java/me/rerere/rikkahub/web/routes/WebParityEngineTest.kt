package me.rerere.rikkahub.web.routes

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.buildJsonObject
import kotlin.uuid.Uuid
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.favorite.setNodeFavorite
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.service.ChatForegroundGate
import me.rerere.rikkahub.service.chat.WebCompanionTurns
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
 * B8b W9/W10/W12: a note typed in the browser while a reply runs steers it like the phone's arrow,
 * and the turn stays the browser's; a new chat starts under the browser's own assistant; a star
 * from the browser is the app's star.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebParityEngineTest {

    private var rig: ChatEngineRig? = null
    private val marked = mutableListOf<Uuid>()

    @After
    fun tearDown() {
        marked.forEach(WebCompanionTurns::clear)
        rig?.close()
    }

    @Test
    fun `a browser note while a tool runs goes into the task and keeps the web mark`() {
        val proceed = CompletableDeferred<Unit>()
        val slowTool = Tool(
            name = "get_time_info",
            description = "time",
            parameters = { InputSchema.Obj(buildJsonObject {}) },
            execute = {
                proceed.await()
                listOf(UIMessagePart.Text("""{"time":"12:00"}"""))
            },
        )
        val rig = ChatEngineRig(listOf(slowTool)).also { rig = it }
        rig.provider.script(MODEL_ID, toolCall("c1", "get_time_info", "{}"), reply("Done, blue it is."))
        val id = rig.newChat().also(marked::add)

        rig.send(id, "pick a colour")
        rig.awaitState(id) { conv -> conv.currentMessages.lastOrNull()?.getTools()?.isNotEmpty() == true }
        assertEquals("steered", rig.drive { webSteer(rig.service, id, "use the blue one") })
        assertTrue("the browser's note does not give YOLO back", WebCompanionTurns.isWebTurn(id))
        proceed.complete(Unit)
        rig.awaitIdle(id)

        val saved = rig.persisted(id)!!.currentMessages.last()
        assertEquals(listOf("use the blue one"), saved.annotations.filterIsInstance<UIMessageAnnotation.Steer>().map { it.text })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `with nothing running the note is sent as a message of the browser's`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("Hello."))
        val id = rig.newChat().also(marked::add)

        assertEquals("sent", rig.drive { webSteer(rig.service, id, "hello there") })
        val chat = rig.awaitIdle(id)

        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT), chat.currentMessages.map { it.role })
        assertEquals("hello there", chat.currentMessages.first().toText())
        assertTrue(WebCompanionTurns.isWebTurn(id))
    }

    @Test
    fun `a new chat starts under the browser's assistant, not the phone's`() {
        val browsers = Assistant(name = "Browser's pick")
        val rig = ChatEngineRig(configure = { it.copy(assistants = it.assistants + browsers) }).also { rig = it }
        val phones = rig.settings.settingsFlow.value.assistantId

        val id = Uuid.random()
        rig.drive { rig.service.initializeConversation(id, newChatAssistantId = browsers.id) }
        assertEquals(browsers.id, rig.service.getConversationFlow(id).value.assistantId)
        assertEquals("the phone keeps its own", phones, rig.settings.settingsFlow.value.assistantId)

        val plain = Uuid.random()
        rig.drive { rig.service.initializeConversation(plain) }
        assertEquals(phones, rig.service.getConversationFlow(plain).value.assistantId)
    }

    @Test
    fun `a star set from the browser is the app's star, and comes off the same way`() {
        val rig = ChatEngineRig().also { rig = it }
        val id = rig.newChat(history = listOf(me.rerere.ai.ui.UIMessage.user("q"), me.rerere.ai.ui.UIMessage.assistant("keep this")))
        val favorites = rig.koin.get<FavoriteRepository>()
        val chat = rig.service.getConversationFlow(id).value
        val node = chat.messageNodes.last()

        rig.drive { setNodeFavorite(favorites, rig.service, id, chat.title, node, favorite = true) }
        assertTrue(rig.drive { favorites.isNodeFavorited(id, node.id) })
        assertTrue("the open chat shows it", rig.service.getConversationFlow(id).value.messageNodes.last().isFavorite)

        rig.drive { setNodeFavorite(favorites, rig.service, id, chat.title, node, favorite = false) }
        assertFalse(rig.drive { favorites.isNodeFavorited(id, node.id) })
        assertFalse(rig.service.getConversationFlow(id).value.messageNodes.last().isFavorite)
    }

    // ---- Review fix round ----------------------------------------------------------------------

    @Test
    fun `a browser note that lands after the last step goes out as the browser's, without his YOLO`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("Hello world", pauseAfterChunk = 1), reply("Noted."))
        val id = rig.newChat().also(marked::add)
        rig.send(id, "hi")
        val gate = rig.provider.gate(MODEL_ID, 1)
        rig.awaitGate(gate)

        // The reply is on its one and only step: the note is read by no step of this turn.
        assertEquals("steered", rig.drive { webSteer(rig.service, id, "use the blue one") })
        gate.release()
        rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.size == 4 }
        val chat = rig.awaitIdle(id)

        assertEquals("use the blue one", chat.currentMessages[2].toText())
        assertEquals("Noted.", chat.currentMessages[3].toText())
        assertTrue("the follow-up is still the browser's turn", WebCompanionTurns.isWebTurn(id))
    }

    @Test
    fun `his own note that lands after the last step gives YOLO back`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("Hello world", pauseAfterChunk = 1), reply("Noted."))
        val id = rig.newChat().also(marked::add)
        rig.send(id, "hi")
        val gate = rig.provider.gate(MODEL_ID, 1)
        rig.awaitGate(gate)

        assertTrue(rig.drive { rig.service.steer(id, "use the blue one") })
        // The browser acts in between: only his note, sent after the reply, gives YOLO back.
        WebCompanionTurns.mark(id)
        gate.release()
        rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.size == 4 }
        rig.awaitIdle(id)

        assertFalse(WebCompanionTurns.isWebTurn(id))
    }

    @Test
    fun `a message the browser queued is still the browser's when it is sent, whatever he typed meanwhile`() {
        val seen = mutableListOf<Boolean>()
        var chatId: Uuid? = null
        // A classified read, so it runs unasked whatever the mark says; it records the mark.
        val probe = Tool(
            name = "get_time_info",
            description = "time",
            parameters = { InputSchema.Obj(buildJsonObject {}) },
            execute = {
                seen += WebCompanionTurns.isWebTurn(chatId!!)
                listOf(UIMessagePart.Text("""{"time":"12:00"}"""))
            },
        )
        val rig = ChatEngineRig(listOf(probe)).also { rig = it }
        rig.provider.script(
            MODEL_ID,
            reply("First.", pauseAfterChunk = 1),
            toolCall("c1", "get_time_info", "{}"),
            reply("Browser's answer."),
            reply("His answer."),
        )
        val id = rig.newChat().also(marked::add).also { chatId = it }
        rig.send(id, "hi")
        val gate = rig.provider.gate(MODEL_ID, 1)
        rig.awaitGate(gate)

        // The browser's "Send after this reply" (the route marks, then sends as the browser's)...
        rig.drive {
            WebCompanionTurns.mark(id)
            rig.service.sendMessage(id, listOf(UIMessagePart.Text("from the browser")), webTurn = true)
        }
        // ...then he types on the phone, which clears the mark at once.
        rig.drive { rig.service.sendMessage(id, listOf(UIMessagePart.Text("from the phone")), ownerTyped = true) }
        gate.release()
        rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.size == 6 }
        rig.awaitIdle(id)

        assertEquals("the browser's turn ran as the browser's", listOf(true), seen)
        assertFalse("his own turn gave YOLO back", WebCompanionTurns.isWebTurn(id))
    }

    @Test
    fun `the browser's stream opening a new chat keeps what its first message set up`() {
        val browsers = Assistant(name = "Browser's pick")
        val ready = CompletableDeferred<Unit>()
        // The send's turn waits for the foreground service, as on a phone that is slow to grant it.
        val slowForeground = object : ChatForegroundGate {
            override fun start(context: Context) = Unit
            override fun stop(context: Context) = Unit
            override suspend fun awaitReady(): Boolean {
                ready.await()
                return true
            }
        }
        val rig = ChatEngineRig(foregroundGate = slowForeground, configure = { it.copy(assistants = it.assistants + browsers) })
            .also { rig = it }
        rig.provider.script(MODEL_ID, reply("Hello."))
        val model = rig.model.id
        val id = Uuid.random().also(marked::add)

        // POST /messages: the chat is set up under the browser's assistant and model, the send waits.
        rig.drive {
            rig.service.initializeConversation(id, newChatAssistantId = browsers.id)
            rig.service.updateConversationState(id) { it.copy(chatModelId = model) }
            rig.service.sendMessage(id, listOf(UIMessagePart.Text("hi")), webTurn = true)
        }
        // GET /stream opens the same chat before the turn wrote anything.
        rig.drive { rig.service.initializeConversation(id) }
        val live = rig.service.getConversationFlow(id).value
        assertEquals(browsers.id, live.assistantId)
        assertEquals(model, live.chatModelId)

        ready.complete(Unit)
        rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.size == 2 }
        val chat = rig.awaitIdle(id)
        assertEquals(browsers.id, chat.assistantId)
        assertEquals("hi", chat.currentMessages.first().toText())
    }
}

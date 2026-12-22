package me.rerere.rikkahub.service

import android.app.Application
import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Which model a turn goes to, and what stops it before a word is asked: smart routing, a chat with no
 * usable model or a switched-off provider, a model that cannot use tools, an MCP server with a name
 * no provider accepts. They record what the app does today.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TurnModelScenarioTest {

    private var rig: ChatEngineRig? = null
    private val unattended = mutableListOf<Uuid>()

    @After
    fun tearDown() {
        unattended.forEach(HeadlessConversations::unmark)
        rig?.close()
    }

    private val fast = Model(modelId = "rig-fast", displayName = "Fast", abilities = listOf(ModelAbility.TOOL))

    private fun newRig(configure: (Settings) -> Settings): ChatEngineRig = ChatEngineRig(configure = configure).also {
        rig = it
        it.provider.sideAnswer = GatedScriptedProvider.Companion::afterTheTurn
    }

    private fun Settings.withModels(change: (List<Model>) -> List<Model>): Settings =
        copy(providers = providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = change(p.models)) })

    private fun routing(s: Settings): Settings =
        s.withModels { it + fast }.copy(fastModelId = fast.id, smartRoutingEnabled = true, enablePlanningPass = false)

    private fun ChatEngineRig.asked(): List<String> = provider.requests.filter { it.streamed }.map { it.modelId }

    private fun ChatEngineRig.cards(id: Uuid): List<ChatError> = service.errors.value.filter { it.conversationId == id }

    // ---- smart routing ----

    @Test
    fun `smart routing sends a short message to the fast model and a real task to the chat's own`() {
        val rig = newRig(::routing)
        rig.provider.script(fast.modelId, reply("Hello Sam."))
        rig.provider.script(MODEL_ID, reply("The lake house is cheaper."))
        val id = rig.newChat()

        rig.send(id, "hi there")
        rig.awaitIdle(id, timeoutMs = 10_000)
        rig.send(id, "Compare the two houses in detail")
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(listOf(fast.modelId, MODEL_ID), rig.asked())
        assertNull("the choice is for one turn: the chat keeps no model of its own", rig.persisted(id)!!.chatModelId)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `smart routing leaves a very long chat on its model`() {
        val rig = newRig(::routing)
        rig.provider.script(MODEL_ID, reply("Hello Sam."))
        val id = rig.newChat(listOf(UIMessage.user("Read this " + "w".repeat(70_000)), UIMessage.assistant("Read.")))

        rig.send(id, "thanks")
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(listOf(MODEL_ID), rig.asked())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `smart routing never moves a room member from its model`() {
        val leonieModel = Model(modelId = "rig-leonie", displayName = "Leonie model")
        val leonie = Assistant(name = "Leonie", chatModelId = leonieModel.id)
        val rig = newRig { s -> routing(s).let { r -> r.withModels { it + leonieModel }.copy(assistants = r.assistants + leonie) } }
        rig.provider.script(leonieModel.modelId, reply("Hello Sam."))
        val id = rig.newChat()
        rig.openRoom(id, listOf(leonie.id))

        rig.send(id, "@Leonie hi")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.speakerId == leonie.id && it.toText() == "Hello Sam." } }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(listOf(leonieModel.modelId), rig.asked())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `smart routing leaves an unattended run on its model`() {
        val rig = newRig(::routing)
        rig.provider.script(MODEL_ID, reply("Hello Sam."))
        val id = rig.newChat()
        HeadlessConversations.mark(id)
        unattended += id

        rig.send(id, "hi there")
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(listOf(MODEL_ID), rig.asked())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    // ---- no model to ask ----

    /** Sends into a chat that has no model to ask: one card that starts with [says], nothing sent, the queue held. */
    private fun assertStoppedBeforeAsking(rig: ChatEngineRig, says: String, prepare: (Uuid) -> Unit = {}) {
        val id = rig.newChat()
        prepare(id)
        // Held open as the chat screen holds it: an idle session is dropped, and its queue with it.
        rig.service.getOrCreateSession(id).acquire()

        rig.send(id, "hi")
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("nothing was sent", 0, rig.provider.requests.size)
        val card = rig.cards(id).single()
        assertTrue("the card says why: ${card.error.message}", card.error.message.orEmpty().startsWith(says))
        assertEquals(rig.app.getString(R.string.error_title_send_message), card.title)
        assertEquals("with Retry and Switch model", ChatErrorOrigin.REPLY, card.origin)
        assertTrue("what he queues next waits", rig.service.queueState(id)!!.paused)
        assertEquals("his message is kept, with no reply", listOf(MessageRole.USER), live.currentMessages.map { it.role })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `with no model picked the turn says so and stops`() {
        assertStoppedBeforeAsking(newRig { it.copy(chatModelId = Uuid.random()) }, says = "No chat model selected.")
    }

    @Test
    fun `today, a chat whose own model was removed does not fall back to the default model`() {
        val rig = newRig { it }
        assertStoppedBeforeAsking(rig, says = "No chat model selected.") { id ->
            rig.drive {
                rig.service.updateConversationState(id) { it.copy(chatModelId = Uuid.random()) }
                rig.service.persistLiveState(id)
            }
        }
    }

    @Test
    fun `a switched-off provider is never asked`() {
        val rig = newRig { s -> s.copy(providers = s.providers.map { (it as ProviderSetting.OpenAI).copy(enabled = false) }) }
        assertStoppedBeforeAsking(rig, says = "Provider 'Rig' is disabled")
    }

    // ---- a model that cannot use tools ----

    private fun Settings.withoutToolModel(): Settings = withModels { list -> list.map { it.copy(abilities = emptyList()) } }

    /** Nothing listens there, so the app's own attempt to connect ends at once. */
    private fun mcpServer(name: String) = McpServerConfig.StreamableHTTPServer(
        commonOptions = McpCommonOptions(name = name, tools = listOf(McpTool(name = "search_docs", description = "searches"))),
        url = "http://127.0.0.1:9/mcp",
    )

    private fun Settings.withServer(server: McpServerConfig, on: (Assistant) -> Boolean = { true }): Settings =
        copy(mcpServers = listOf(server), assistants = assistants.map { if (on(it)) it.copy(mcpServers = setOf(server.id)) else it })

    /** The turn is answered, and the one card (if any) is the "cannot use tools" warning. */
    private fun assertAnswered(rig: ChatEngineRig, warned: Boolean, afterTheChatIsMade: () -> Unit = {}) {
        rig.provider.script(MODEL_ID, reply("Hello Sam."))
        val id = rig.newChat()
        rig.service.getOrCreateSession(id).acquire()
        afterTheChatIsMade()

        rig.send(id, "hi")
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("Hello Sam.", live.currentMessages.last().toText())
        val cards = rig.cards(id)
        assertEquals(cards.map { it.error.message }.toString(), if (warned) 1 else 0, cards.size)
        cards.forEach { card ->
            assertEquals(rig.app.getString(R.string.tools_warning), card.error.message)
            assertEquals(rig.app.getString(R.string.error_title_tool_unavailable), card.title)
            assertEquals("a notice, not a failed reply", ChatErrorOrigin.WARNING, card.origin)
        }
        assertFalse(rig.service.queueState(id)!!.paused)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `web search with a model that cannot use tools gives one warning and an answer`() {
        assertAnswered(newRig { s -> s.withoutToolModel().let { r -> r.copy(assistants = r.assistants.map { it.copy(enableWebSearch = true) }) } }, warned = true)
    }

    @Test
    fun `an MCP server with a model that cannot use tools gives one warning and an answer`() {
        val other = Assistant(name = "Rex")
        val rig = newRig { s ->
            s.withoutToolModel().let { r -> r.copy(assistants = r.assistants + other) }.withServer(mcpServer("docs")) { it.id != other.id }
        }
        // The chat's own assistant has the server; Rex, whom he picks before he sends, has none.
        assertAnswered(rig, warned = true) { rig.pick(other) }
    }

    private fun ChatEngineRig.pick(assistant: Assistant) {
        drive { settings.update { it.copy(assistantId = assistant.id) } }
        awaitValue { settings.settingsFlow.value.takeIf { it.assistantId == assistant.id } }
    }

    @Test
    fun `a model that cannot use tools is fine when nothing needs them`() {
        assertAnswered(newRig { s -> s.withoutToolModel() }, warned = false)
    }

    // ---- an MCP server with a name no provider accepts ----

    @Test
    fun `a bad MCP server name stops the turn with one card`() {
        val rig = newRig { s -> s.withServer(mcpServer("my docs")) }
        val id = rig.newChat()
        rig.service.getOrCreateSession(id).acquire()

        rig.send(id, "hi")
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("nothing was sent, no title or extraction either", 0, rig.provider.requests.size + rig.provider.sideRequests.size)
        val card = rig.cards(id).single()
        assertEquals(rig.app.getString(R.string.error_mcp_invalid_server_name, "my docs"), card.error.message)
        assertTrue("what he queues next waits", rig.service.queueState(id)!!.paused)
        assertEquals(listOf("hi"), live.currentMessages.map { it.toText() })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `the servers of the chat's own assistant decide, not those of the one picked now`() {
        val other = Assistant(name = "Rex")
        val rig = newRig { s ->
            val server = mcpServer("my docs")
            s.copy(assistants = s.assistants + other).withServer(server) { it.id != other.id }
        }
        val his = rig.newChat()
        // He switches to Rex, who has no server, and makes a chat there.
        rig.pick(other)
        val rexs = rig.newChat()
        rig.provider.script(MODEL_ID, reply("Hello Sam."))

        rig.send(his, "hi")
        rig.awaitIdle(his, timeoutMs = 10_000)
        assertEquals("the first chat still has the bad server", 1, rig.cards(his).size)
        assertEquals(0, rig.provider.requests.size)

        rig.send(rexs, "hi")
        rig.awaitIdle(rexs, timeoutMs = 10_000)
        assertEquals("Rex's chat does not", 0, rig.cards(rexs).size)
        assertEquals(listOf(MODEL_ID), rig.asked())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a room member with a bad MCP server name fails alone and the room goes on`() {
        val rexModel = Model(modelId = "rig-rex", displayName = "Rex model", abilities = listOf(ModelAbility.TOOL))
        val rex = Assistant(name = "Rex", chatModelId = rexModel.id)
        val rig = newRig { s ->
            s.withModels { it + rexModel }.let { r -> r.copy(assistants = r.assistants + rex) }.withServer(mcpServer("my docs")) { it.id == rex.id }
        }
        val id = rig.newChat()
        rig.openRoom(id, listOf(rex.id))
        rig.service.getOrCreateSession(id).acquire()

        rig.send(id, "@Rex which train?")
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("Rex was never asked", 0, rig.asked().size)
        assertEquals(rig.app.getString(R.string.error_mcp_invalid_server_name, "my docs"), rig.cards(id).single().error.message)
        assertEquals(listOf("failed"), live.roomConfig.lastRound?.outcomes?.map { it.outcome })
        assertFalse("the room's queue is not held", rig.service.queueState(id)!!.paused)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    private fun ChatEngineRig.openRoom(id: Uuid, members: List<Uuid>) = drive {
        service.updateConversationState(id) { c ->
            c.copy(
                title = "Weekend",
                roomMode = RoomMode.OPEN_FLOOR,
                roomHostId = c.assistantId,
                participants = members,
                roomConfig = c.roomConfig.copy(kind = RoomKind.SOCIAL),
            )
        }
        service.persistLiveState(id)
    }
}

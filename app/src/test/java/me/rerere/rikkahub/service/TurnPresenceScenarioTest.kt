package me.rerere.rikkahub.service

import android.app.Application
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.DenialSource
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.ai.mcp.buildMcpToolName
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.TelegramOwnerChat
import me.rerere.rikkahub.data.commitments.CommitmentStore
import me.rerere.rikkahub.data.companion.CompanionPreferences
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import me.rerere.rikkahub.data.intentions.CueOrigins
import me.rerere.rikkahub.data.intentions.CueSpec
import me.rerere.rikkahub.data.intentions.CueTypes
import me.rerere.rikkahub.data.intentions.Intentions
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.data.repository.TelegramChatRepository
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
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
 * What a turn leaves out when he is not in it: one the app wrote, one that runs on its own, one
 * someone else started. A shell call waits for him whatever he allowed, his home network stays out of
 * reach, a run nobody reads makes no extra calls and is told nothing about him, and his intentions
 * reach nobody else. And what still asks in his own turn with YOLO on. The rules have their own
 * tests; here the turn itself applies them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TurnPresenceScenarioTest {

    private var rig: ChatEngineRig? = null
    private val stepsBefore = ToolRuntimeLimits.maxToolSteps
    private val ownerLookup = TelegramOwnerChat.lookup
    private val marked = mutableListOf<Uuid>()
    private var yolo = false

    @After
    fun tearDown() {
        ToolRuntimeLimits.maxToolSteps = stepsBefore
        TelegramOwnerChat.lookup = ownerLookup
        marked.forEach(HeadlessConversations::unmark)
        // One switch for the whole test run: left on, every later class's calls would run unasked.
        if (yolo) rig?.let { r -> r.drive { r.koin.get<ToolApprovalPreferences>().setYolo(false) } }
        rig?.close()
    }

    private val fast = Model(modelId = "rig-fast", displayName = "Fast")

    private fun GatedScriptedProvider.Recorded.text(): String = messages.joinToString("\n") { it.toText() }

    /** A message the app wrote itself, as after a command that ran in the background. */
    private fun ChatEngineRig.sendAsTheApp(id: Uuid, text: String) {
        service.sendMessageForTurn(id, listOf(UIMessagePart.Text(text)), appOrigin = AppOrigin.TERMUX)
    }

    private fun ChatEngineRig.onlyCall(id: Uuid): UIMessagePart.Tool = persisted(id)!!.currentMessages.flatMap { it.getTools() }.single()

    // ---- YOLO ----

    /** The commands that ran. */
    private val runs = AtomicInteger()

    private val shell = Tool(
        name = "termux_run_command",
        description = "test tool",
        needsApproval = { true },
        execute = {
            runs.incrementAndGet()
            listOf(UIMessagePart.Text("ok"))
        },
    )

    private fun yoloRig(vararg tools: Tool): ChatEngineRig = ChatEngineRig(tools.toList()).also { made ->
        rig = made
        yolo = true
        made.drive { made.koin.get<ToolApprovalPreferences>().setYolo(true) }
    }

    @Test
    fun `with YOLO on a risky command still waits for him once outside text is in the chat`() {
        val search = Tool(name = "search_web", description = "test tool", execute = { listOf(UIMessagePart.Text("a page's words")) })
        val rig = yoloRig(shell, search)
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "search_web", """{"query":"free space"}"""),
            toolCall("call-2", "termux_run_command", """{"command":"rm -r notes"}"""),
            reply("never asked for"),
        )
        val id = rig.newChat()

        rig.send(id, "make some room")
        rig.awaitIdle(id, timeoutMs = 10_000)

        val calls = rig.persisted(id)!!.currentMessages.flatMap { it.getTools() }
        assertEquals("the search ran unasked, the command waits", listOf(false, true), calls.map { it.isPending })
        assertEquals(0, runs.get())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    // ---- a turn the app wrote ----

    @Test
    fun `with YOLO on a shell command runs in his own turn and waits for him in one the app wrote`() {
        val rig = yoloRig(shell)
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "termux_run_command", """{"command":"ls"}"""),
            reply("Done."),
            toolCall("call-2", "termux_run_command", """{"command":"ls"}"""),
            reply("never asked for"),
        )
        val his = rig.newChat()
        val report = rig.newChat()

        rig.send(his, "list the files")
        rig.awaitIdle(his, timeoutMs = 10_000)
        assertEquals("YOLO: his own turn does not ask", 1, runs.get())

        rig.sendAsTheApp(report, "The backup finished.")
        rig.awaitIdle(report, timeoutMs = 10_000)
        assertTrue("it waits with a card: ${rig.onlyCall(report)}", rig.onlyCall(report).isPending)
        assertEquals("nothing ran while he is away", 1, runs.get())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a tool of an MCP server on his network is refused in a turn the app wrote`() {
        // Nothing listens there, so the app's own attempt to connect ends at once.
        val server = McpServerConfig.StreamableHTTPServer(
            commonOptions = McpCommonOptions(name = "docs", tools = listOf(McpTool(name = "search_docs", description = "searches"))),
            url = "http://127.0.0.1:9/mcp",
        )
        val rig = ChatEngineRig { s ->
            s.copy(mcpServers = listOf(server), assistants = s.assistants.map { it.copy(mcpServers = setOf(server.id), toolSearchEnabled = false) })
        }.also { rig = it }
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", buildMcpToolName(server.id, "docs", "search_docs"), "{}"),
            reply("I cannot reach it now."),
        )
        val id = rig.newChat()

        rig.sendAsTheApp(id, "The backup finished.")
        rig.awaitIdle(id, timeoutMs = 10_000)

        val refused = rig.onlyCall(id).approvalState
        assertEquals(refused.toString(), DenialSource.NOT_PRESENT, (refused as? ToolApprovalState.Denied)?.source)
        assertEquals("the model is told and goes on", 2, rig.provider.requests.size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    // ---- a run on its own ----

    private fun ChatEngineRig.turnsWithHim(companion: CompanionPreferences): Long =
        drive { companion.snapshot() }.perAssistant.getValue(settings.settingsFlow.value.assistantId.toString()).turns

    @Test
    fun `a run nobody reads makes no extra calls, is told nothing about him and leaves no unread dot`() {
        ToolRuntimeLimits.maxToolSteps = 1
        // A read the policy runs anywhere; its result reports an effect, which is what the check after a turn looks at.
        val time = Tool(
            name = "get_time_info",
            description = "time",
            parameters = { InputSchema.Obj(buildJsonObject {}) },
            execute = { listOf(UIMessagePart.Text("""{"time":"12:00","effect":"verified"}""")) },
        )
        val rig = ChatEngineRig(listOf(time)) { s ->
            s.copy(
                providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + fast) },
                fastModelId = fast.id,
                enablePlanningPass = false,
            )
        }.also { rig = it }
        rig.provider.sideAnswer = GatedScriptedProvider.Companion::afterTheTurn
        val companion = rig.companionInMemory()
        rig.drive { companion.recordTurn(rig.settings.settingsFlow.value.assistantId.toString(), "an earlier chat") }
        rig.provider.script(fast.modelId, reply("GIVE_UP: There is nothing else to read."))
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "get_time_info", "{}"),
            reply("It is noon."),
            toolCall("call-2", "get_time_info", "{}"),
            reply("It is noon."),
        )
        val alone = rig.newChat()
        val his = rig.newChat()
        HeadlessConversations.mark(alone)
        marked += alone

        rig.send(alone, "Write down the time")
        rig.awaitIdle(alone, timeoutMs = 10_000)
        rig.awaitState(alone, timeoutMs = 10_000) { it.title == "A short title" }
        assertEquals("the step and its closing words, no reflection", listOf(MODEL_ID, MODEL_ID), rig.provider.requests.map { it.modelId })
        assertFalse("it does not know him", rig.provider.requests.any { "## Continuity" in it.text() })

        // The same turn in his own chat does all of it: once each, so none of it was the run's.
        rig.send(his, "Write down the time")
        rig.awaitIdle(his, timeoutMs = 10_000)
        assertEquals("one reflection", 1, rig.provider.requests.count { it.modelId == fast.modelId })
        assertTrue("## Continuity" in rig.provider.requests.last { it.modelId == MODEL_ID }.text())
        rig.awaitValue { rig.provider.sideRequests.firstOrNull { CHECK in it.text() } }
        rig.awaitValue { rig.turnsWithHim(companion).takeIf { it >= 2 } }
        rig.awaitValue { rig.drive { rig.repo.readMarks(his) }?.takeIf { it.replyDoneAt > 0 } }

        assertEquals("one check", 1, rig.provider.sideRequests.count { CHECK in it.text() })
        assertEquals("the earlier turn and this one", 2L, rig.turnsWithHim(companion))
        assertEquals("no unread dot for the run", 0L, rig.drive { rig.repo.readMarks(alone) }!!.replyDoneAt)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    // ---- his intentions ----

    @Test
    fun `an intention on a topic is brought up in his own chat and in no other kind of turn`() {
        val leonieModel = Model(modelId = "rig-leonie", displayName = "Leonie model")
        val leonie = Assistant(name = "Leonie", chatModelId = leonieModel.id)
        val rig = ChatEngineRig { s: Settings ->
            s.copy(
                providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + leonieModel) },
                assistants = s.assistants + leonie,
            )
        }.also { rig = it }
        TelegramOwnerChat.lookup = { OWNER }
        rig.drive {
            val id = rig.koin.get<CommitmentStore>().add("Ask Rauf about the Lighthouse ablation")
            rig.koin.get<Intentions>().attach(id, CueSpec(type = CueTypes.TOPIC, keywords = listOf("Lighthouse")), CueOrigins.EXPLICIT, armed = true)
        }
        rig.provider.script(MODEL_ID, *Array(4) { reply("Well.") })
        rig.provider.script(leonieModel.modelId, reply("Well."))
        val question = "How is the Lighthouse paper going?"

        fun sentTo(id: Uuid, send: () -> Unit = { rig.send(id, question) }): String {
            val before = rig.provider.requests.size
            send()
            rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.lastOrNull()?.toText() == "Well." }
            rig.awaitIdle(id, timeoutMs = 10_000)
            return rig.provider.requests.drop(before).single { it.streamed }.text()
        }

        val run = rig.newChat().also { HeadlessConversations.mark(it); marked += it }
        assertFalse("a run on its own", INTENTION in sentTo(run))

        val incognito = rig.newChat()
        rig.service.getOrCreateSession(incognito).acquire()
        rig.service.updateConversationState(incognito) { it.copy(isEphemeral = true) }
        assertFalse("an incognito chat", INTENTION in sentTo(incognito))

        val room = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(room) { c ->
                c.copy(
                    title = "Weekend",
                    roomMode = RoomMode.OPEN_FLOOR,
                    roomHostId = c.assistantId,
                    participants = listOf(leonie.id),
                    roomConfig = c.roomConfig.copy(kind = RoomKind.SOCIAL),
                )
            }
            rig.service.persistLiveState(room)
        }
        assertFalse("a room", INTENTION in sentTo(room) { rig.send(room, "@Leonie $question") })

        val group = rig.newChat()
        rig.drive {
            rig.koin.get<TelegramChatRepository>()
                .upsert(TelegramChatEntity(chatId = GROUP, conversationId = group.toString(), createdAtMs = 0, lastMessageAtMs = 0))
        }
        // Not marked as a run of the app's: only who wrote it keeps the line out.
        val toAGroup = sentTo(group) {
            rig.service.sendMessageForTurn(group, listOf(UIMessagePart.Text(question)), ownerTyped = true, notPresent = true)
        }
        assertFalse("someone else's chat: $toAGroup", INTENTION in toAGroup)

        assertTrue("his own chat", INTENTION in sentTo(rig.newChat()))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    private companion object {
        const val OWNER = 7L
        const val GROUP = -100_555L

        /** How the check after a turn opens. */
        const val CHECK = "You check an assistant's report"

        const val INTENTION = "Open intention on this topic: Ask Rauf about the Lighthouse ablation"
    }
}

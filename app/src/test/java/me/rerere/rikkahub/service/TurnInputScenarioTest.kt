package me.rerere.rikkahub.service

import android.app.Application
import android.content.Context
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.ai.memory.EmbeddingGateway
import me.rerere.rikkahub.data.ai.memory.encodeFloats
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.LocalToolSource
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.AssistantRegex
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.subagent.SubAgentToolScopes
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What a turn starts with: the memories it recalls and the question it recalls them by, what the chat
 * itself sets, the tools it offers, the steps it may take, what a second try is told, a chat repaired
 * after the app was killed, and what is on disk before a call with side effects runs. (That each
 * thing a turn has to say reaches the generation loop at all: TurnArgumentsScenarioTest.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TurnInputScenarioTest {

    private var rig: ChatEngineRig? = null
    private val stepsBefore = ToolRuntimeLimits.maxToolSteps
    private val limited = mutableListOf<Uuid>()

    @After
    fun tearDown() {
        ToolRuntimeLimits.maxToolSteps = stepsBefore
        limited.forEach {
            ToolRuntimeLimits.clearConversationMaxToolSteps(it.toString())
            SubAgentToolScopes.remove(it)
        }
        rig?.close()
    }

    private val fast = Model(modelId = "rig-fast", displayName = "Fast")

    private fun newRig(tools: List<Tool> = emptyList(), recordQueries: Boolean = false, configure: (Settings) -> Settings = { it }) =
        ChatEngineRig(tools, recordQueries = recordQueries, configure = configure).also { rig = it }

    private fun withMemory(s: Settings): Settings =
        s.copy(assistants = s.assistants.map { it.copy(enableMemory = true, useGlobalMemory = true) })

    private fun tool(name: String, answer: String = "ok") = Tool(
        name = name,
        description = "test tool",
        parameters = { InputSchema.Obj(buildJsonObject {}) },
        execute = { listOf(UIMessagePart.Text(answer)) },
    )

    private fun GatedScriptedProvider.Recorded.text(): String = messages.joinToString("\n") { it.toText() }

    // ---- memory ----

    @Test
    fun `an incognito chat is offered no memory tools`() {
        val rig = newRig(configure = ::withMemory)
        rig.provider.script(MODEL_ID, reply("Noted."), reply("Noted."))
        val open = rig.newChat()
        val incognito = rig.newChat()
        // Held open as the chat screen holds it: a chat with no message yet lives in memory only.
        rig.service.getOrCreateSession(incognito).acquire()
        rig.service.updateConversationState(incognito) { it.copy(isEphemeral = true) }

        rig.send(open, "I keep bees")
        rig.awaitIdle(open, timeoutMs = 10_000)
        rig.send(incognito, "I keep bees")
        rig.awaitIdle(incognito, timeoutMs = 10_000)

        val (offered, offeredIncognito) = rig.provider.requests.map { sent -> sent.toolNames.filter { it.startsWith("memory") } }
        assertTrue("an ordinary chat can remember: $offered", offered.isNotEmpty())
        assertEquals("a private one cannot", emptyList<String>(), offeredIncognito)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `with memory off for a chat nothing is recalled, pinned memories included`() {
        val rig = newRig(recordQueries = true, configure = ::withMemory)
        val memories = rig.koin.get<MemoryRepository>()
        rig.drive {
            val pinned = memories.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "The owner is allergic to penicillin")
            memories.setPinned(pinned.id, true)
        }
        rig.provider.script(MODEL_ID, reply("Rest."), reply("Rest."))
        val on = rig.newChat()
        val off = rig.newChat()
        // Held open as the chat screen holds it: a chat with no message yet lives in memory only.
        rig.service.getOrCreateSession(off).acquire()
        rig.drive { rig.service.setConversationMemoryEnabled(off, false) }

        fun recallsWhile(id: Uuid): Int {
            rig.queries.clear()
            rig.send(id, "What helps against a sore throat?")
            rig.awaitIdle(id, timeoutMs = 10_000)
            return rig.queries.count { "FROM memoryentity" in it && "ORDER BY pinned DESC" in it }
        }

        assertTrue("with memory on the pool is read", recallsWhile(on) > 0)
        assertTrue(rig.provider.requests.last().text(), rig.provider.requests.last().text().contains("allergic to penicillin"))
        assertEquals("with memory off it is not even read", 0, recallsWhile(off))
        assertFalse(rig.provider.requests.last().text().contains("allergic to penicillin"))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `memories are recalled by his last message and the one before it, each on its own`() {
        val asked = CopyOnWriteArrayList<String>()
        val rig = newRig(configure = ::withMemory)
        // Every text means the same to it, so whatever is stored is a match.
        val gateway = object : EmbeddingGateway {
            override fun enqueue(memoryId: Int, content: String) = Unit
            override suspend fun embedText(text: String): FloatArray? = floatArrayOf(1f, 0f).also { asked += text }
            override suspend fun backfill(batchSize: Int): Int = 0
            override suspend fun currentModelId(): String? = "test-model"
        }
        rig.koin.loadModules(listOf(module { single<EmbeddingGateway> { gateway } }), allowOverride = true)
        rig.drive {
            val row = rig.koin.get<MemoryRepository>().addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "The owner's sister paints")
            rig.db.memoryDao().updateEmbedding(row.id, encodeFloats(floatArrayOf(1f, 0f)), "test-model")
        }
        rig.provider.script(MODEL_ID, reply("A set of brushes."))
        val id = rig.newChat(
            listOf(
                UIMessage.user("How deep is the lake?"),
                UIMessage.assistant("Forty metres."),
                UIMessage.user("When is my sister's birthday?"),
                UIMessage.assistant("In May."),
            ),
        )
        asked.clear()

        rig.send(id, "What should I buy her?")
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(listOf("What should I buy her?", "When is my sister's birthday?"), asked.distinct())
        assertTrue(rig.provider.requests.single().text().contains("The owner's sister paints"))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `memories and tools are read at the same time, neither on the main thread`() {
        val rig = newRig(configure = ::withMemory)
        fun onMain() = Looper.myLooper() == Looper.getMainLooper()
        val recall = CountDownLatch(1)
        val tools = CountDownLatch(1)
        // Each says where it runs and waits for the other to start: one after the other, the first waits in vain.
        val seen = CopyOnWriteArrayList<String>()
        fun meet(what: String, mine: CountDownLatch, others: CountDownLatch) {
            if (mine.count == 0L) return
            mine.countDown()
            val together = others.await(5, TimeUnit.SECONDS)
            seen += "$what ${if (onMain()) "on" else "off"} the main thread, ${if (together) "together" else "alone"}"
        }
        var armed = false
        val gateway = object : EmbeddingGateway {
            override fun enqueue(memoryId: Int, content: String) = Unit
            override suspend fun embedText(text: String): FloatArray? = null
            override suspend fun backfill(batchSize: Int): Int = 0

            // The first thing recall asks for, on the thread the turn gave it.
            override suspend fun currentModelId(): String? {
                if (armed) meet("recall", recall, tools)
                return null
            }
        }
        rig.koin.loadModules(listOf(module { single<EmbeddingGateway> { gateway } }), allowOverride = true)
        rig.toolSourceOverride = object : LocalToolSource {
            override fun getTools(options: List<LocalToolOption>, invocationContext: ToolInvocationContext): List<Tool> {
                if (armed) meet("tools", tools, recall)
                return emptyList()
            }
        }
        rig.provider.script(MODEL_ID, reply("In May."))
        val id = rig.newChat()
        armed = true

        rig.send(id, "When is my sister's birthday?")
        rig.awaitIdle(id, timeoutMs = 20_000)

        assertEquals(listOf("recall off the main thread, together", "tools off the main thread, together"), seen.sorted())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    // ---- what the chat itself sets ----

    @Test
    fun `a chat's own prompt, modes and books reach the model, and the reply is cleaned up as he set it`() {
        val mode = PromptInjection.ModeInjection(name = "Short", content = "Answer in five words.")
        val book = Lorebook(
            name = "Lake",
            entries = listOf(PromptInjection.RegexInjection(name = "Ferry", content = "The ferry is called Alma.", keywords = listOf("ferry"))),
        )
        val rig = newRig { s ->
            s.copy(
                modeInjections = s.modeInjections + mode,
                lorebooks = s.lorebooks + book,
                assistants = s.assistants.map {
                    it.copy(
                        systemPrompt = "You are the assistant.",
                        allowConversationSystemPrompt = true,
                        allowConversationPromptInjection = true,
                        messageTemplate = "{{ message }} (sent from the lake)",
                        regexes = listOf(
                            AssistantRegex(id = Uuid.random(), findRegex = "nine", replaceString = "9:00", affectingScope = setOf(AssistantAffectScope.ASSISTANT)),
                        ),
                    )
                },
            )
        }
        rig.provider.script(MODEL_ID, reply("<think>The timetable says nine.</think>It leaves at nine."))
        val id = rig.newChat()
        rig.service.getOrCreateSession(id).acquire()
        rig.service.updateConversationState(id) {
            it.copy(customSystemPrompt = "You are a boatman.", modeInjectionIds = setOf(mode.id), lorebookIds = setOf(book.id))
        }

        rig.send(id, "When does the ferry leave?")
        rig.awaitIdle(id, timeoutMs = 10_000)

        val sent = rig.provider.requests.single().text()
        assertTrue("the chat's own prompt: $sent", sent.contains("You are a boatman."))
        assertFalse("in place of the assistant's", sent.contains("You are the assistant."))
        assertTrue("the mode he picked", sent.contains("Answer in five words."))
        assertTrue("the book his words open", sent.contains("The ferry is called Alma."))
        assertTrue("his template", sent.contains("When does the ferry leave? (sent from the lake)"))
        val parts = rig.persisted(id)!!.currentMessages.last().parts
        assertEquals("the thinking is kept apart", "The timetable says 9:00.", parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertEquals("and the words are his", "It leaves at 9:00.", parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    // ---- tools and steps ----

    @Test
    fun `a chat limited to some tools is offered only those`() {
        val rig = newRig(listOf(tool("get_time_info"), tool("get_volume"))) { s ->
            s.copy(assistants = s.assistants.map { it.copy(toolSearchEnabled = false) })
        }
        rig.provider.script(MODEL_ID, reply("Noon."), reply("Noon."))
        val whole = rig.newChat()
        val scoped = rig.newChat()
        limited += scoped
        SubAgentToolScopes.set(scoped, listOf("get_time_info"))

        rig.send(whole, "what time is it?")
        rig.awaitIdle(whole, timeoutMs = 10_000)
        rig.send(scoped, "what time is it?")
        rig.awaitIdle(scoped, timeoutMs = 10_000)

        val (all, some) = rig.provider.requests.map { it.toolNames }
        assertTrue(all.toString(), all.containsAll(listOf("get_time_info", "get_volume")))
        // The turn's own note of its plan comes with every chat that has a tool; it is no work of its own.
        assertEquals(listOf("get_time_info"), some - "update_plan")
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a chat is offered the MCP tools of its own assistant, not of the one picked now`() {
        val other = Assistant(name = "Rex", toolSearchEnabled = false)
        // Nothing listens there, so the app's own attempt to connect ends at once.
        val server = McpServerConfig.StreamableHTTPServer(
            commonOptions = McpCommonOptions(name = "docs", tools = listOf(McpTool(name = "search_docs", description = "searches"))),
            url = "http://127.0.0.1:9/mcp",
        )
        val rig = newRig { s ->
            s.copy(
                mcpServers = listOf(server),
                assistants = s.assistants.map { it.copy(toolSearchEnabled = false, mcpServers = setOf(server.id)) } + other,
            )
        }
        rig.provider.script(MODEL_ID, reply("Hello."), reply("Hello."))
        val his = rig.newChat()
        // He switches to Rex, who has no server, and makes a chat there.
        rig.drive { rig.settings.update { it.copy(assistantId = other.id) } }
        rig.awaitValue { rig.settings.settingsFlow.value.takeIf { it.assistantId == other.id } }
        val rexs = rig.newChat()

        rig.send(his, "hi")
        rig.awaitIdle(his, timeoutMs = 10_000)
        rig.send(rexs, "hi")
        rig.awaitIdle(rexs, timeoutMs = 10_000)

        val (offered, offeredByRex) = rig.provider.requests.map { sent -> sent.toolNames.filter { it.startsWith("mcp__") } }
        assertTrue(offered.toString(), offered.single().endsWith("__search_docs"))
        assertEquals(emptyList<String>(), offeredByRex)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a chat with a step limit of its own stops there`() {
        val rig = newRig(listOf(tool("get_time_info"))) { it.copy(enableReflectionRetry = false) }
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "get_time_info", "{}"),
            reply("Read the time; the rest is left."),
            toolCall("call-2", "get_time_info", "{}"),
            reply("It is noon."),
        )
        val capped = rig.newChat()
        val free = rig.newChat()
        limited += capped
        ToolRuntimeLimits.setConversationMaxToolSteps(capped.toString(), 1)

        rig.send(capped, "what time is it?")
        rig.awaitIdle(capped, timeoutMs = 10_000)
        rig.send(free, "what time is it?")
        rig.awaitIdle(free, timeoutMs = 10_000)

        assertEquals("max_steps", rig.persisted(capped)!!.currentMessages.last().stopReason)
        assertNull("the limit is that chat's alone", rig.persisted(free)!!.currentMessages.last().stopReason)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `the plan of a second try is told why the first one stopped`() {
        ToolRuntimeLimits.maxToolSteps = 1
        val rig = newRig(listOf(tool("get_time_info"))) { s ->
            s.copy(
                providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + fast) },
                fastModelId = fast.id,
            )
        }
        rig.provider.sideAnswer = GatedScriptedProvider.Companion::afterTheTurn
        rig.provider.script(
            fast.modelId,
            reply("1. Read the time at both offices"),
            reply("GUIDANCE: Read the south office too, then answer."),
            reply("1. Read the south office\n2. Answer"),
        )
        rig.provider.script(MODEL_ID, toolCall("call-1", "get_time_info", "{}"), reply("Noon in both."))
        val id = rig.newChat()

        rig.send(id, "Find out what time it is at the north and at the south office and tell me which is open.")
        rig.awaitIdle(id, timeoutMs = 10_000)

        val (firstPlan, _, secondPlan) = rig.provider.requests.filter { it.modelId == fast.modelId }.map { it.text() }
        assertFalse(firstPlan, firstPlan.contains("Previous attempt stopped early"))
        assertTrue(secondPlan, secondPlan.contains("[Previous attempt stopped early: Read the south office too, then answer.]"))
        val retry = rig.provider.requests.last { it.modelId == MODEL_ID }.text()
        assertTrue("and the second try carries the new plan: $retry", retry.contains("1. Read the south office"))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    // ---- a chat the app was killed in ----

    @Test
    fun `a call an earlier turn left open is closed before the chat is sent on`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, reply("Bring a coat."))
        val open = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Tool(toolCallId = "call-1", toolName = "get_time_info", input = "{}")))
        val id = rig.newChat(listOf(UIMessage.user("what time is it?"), open, UIMessage.user("and the weather?"), UIMessage.assistant("Cloudy.")))
        assertFalse("open so far", rig.persisted(id)!!.currentMessages[1].getTools().single().isExecuted)

        rig.send(id, "and tomorrow?")
        rig.awaitIdle(id, timeoutMs = 10_000)

        fun UIMessagePart.Tool.answer() = output.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        val sent = rig.provider.requests.single().messages.flatMap { it.getTools() }.single()
        assertTrue("the model reads that it was cut off: $sent", sent.answer().contains("interrupted"))
        val saved = rig.persisted(id)!!.currentMessages[1].getTools().single()
        assertTrue("and so does the chat: $saved", saved.answer().contains("interrupted"))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    // ---- before a request, before a call ----

    @Test
    fun `the phone is asked to keep the app awake before every request, not once a turn`() {
        val asked = AtomicInteger()
        val gate = object : ChatForegroundGate {
            override fun start(context: Context) {
                asked.incrementAndGet()
            }
            override fun stop(context: Context) = Unit
            override suspend fun awaitReady() = true
        }
        val rig = ChatEngineRig(listOf(tool("get_time_info")), foregroundGate = gate).also { rig = it }
        rig.provider.script(MODEL_ID, reply("Hello."), toolCall("call-1", "get_time_info", "{}"), reply("It is noon."))
        fun asksOf(text: String): Int {
            val before = asked.get()
            val id = rig.newChat()
            rig.send(id, text)
            rig.awaitIdle(id, timeoutMs = 10_000)
            return asked.get() - before
        }

        val oneRequest = asksOf("hi")
        val twoRequests = asksOf("what time is it?")

        assertTrue("$oneRequest for one request, $twoRequests for two", twoRequests > oneRequest)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a call with side effects is on disk as started before it runs`() {
        var chat: Uuid? = null
        var onDisk: UIMessagePart.Tool? = null
        var ranAtMs = 0L
        // Runs unasked, and changes something: killed in the middle, the next start must read "may have happened".
        val toast = Tool(
            name = "show_toast",
            description = "test tool",
            execute = {
                ranAtMs = System.currentTimeMillis()
                onDisk = rig!!.repo.getConversationById(chat!!)?.currentMessages?.last()?.getTools()?.singleOrNull()
                listOf(UIMessagePart.Text("shown"))
            },
        )
        val rig = newRig(listOf(toast))
        rig.provider.script(MODEL_ID, toolCall("call-1", "show_toast", """{"text":"Done"}"""), reply("Shown."))
        val id = rig.newChat().also { chat = it }

        rig.send(id, "say done")
        rig.awaitIdle(id, timeoutMs = 20_000)

        val started = onDisk?.executionStartedAt
        assertNotNull("the saved call says it started: $onDisk", started)
        assertEquals("and has no result yet", false, onDisk?.isExecuted)
        // The call waits at most five seconds for that save; an ordinary save is there at once.
        assertTrue("it ran as soon as the mark was saved", ranAtMs - started!! < 4_000)
        assertEquals("Shown.", rig.persisted(id)!!.currentMessages.last().toText().trim())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a workspace command is saved with whether it could see his downloads`() {
        val rig = newRig(listOf(tool("workspace_shell", """{"exit_code":0,"stdout":""}""")))
        rig.provider.script(MODEL_ID, toolCall("call-1", "workspace_shell", """{"command":"ls"}"""), reply("Empty."))
        val id = rig.newChat()

        rig.send(id, "what is in the workspace?")
        rig.awaitIdle(id, timeoutMs = 10_000)

        val command = rig.persisted(id)!!.currentMessages.last().getTools().single()
        assertTrue("it ran unasked", command.isExecuted)
        assertEquals("this chat has no workspace that shows them", JsonPrimitive(false), command.metadata?.get("workspace_download"))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}

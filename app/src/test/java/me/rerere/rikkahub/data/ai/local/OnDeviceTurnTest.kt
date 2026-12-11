package me.rerere.rikkahub.data.ai.local

import android.app.Application
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import me.rerere.ai.agent.ports.AgentLogSink
import me.rerere.ai.agent.ports.AgentMemory
import me.rerere.ai.agent.ports.AgentStrings
import me.rerere.ai.agent.ports.ConversationHistory
import me.rerere.ai.agent.ports.MemoryPromptBlock
import me.rerere.ai.agent.ports.MemorySnapshot
import me.rerere.ai.agent.ports.TurnTelemetry
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.llamacpp.ChatRequestMapper
import me.rerere.rikkahub.data.ai.GenerationChunk
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.SystemPromptBuilder
import me.rerere.rikkahub.data.ai.buildWireMessages
import me.rerere.rikkahub.data.ai.draftPlanBlock
import me.rerere.rikkahub.data.ai.metadata.resolveContextLength
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.testsupport.chat.scriptedChunks
import me.rerere.rikkahub.ui.pages.chat.ContextUsage
import me.rerere.rikkahub.ui.pages.chat.lastAssistantInputTokens
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Turns on a model on the phone through the real generation loop (fake ports, llama.cpp and LiteRT
 * stand-ins, virtual time):
 *  - the chat's context block rides the system message byte for byte from turn to turn, each newest
 *    message carries the memories new to the chat and keeps them on later turns, and the block is
 *    built again when it no longer says what it should (memory off, someone else's turn, a memory
 *    edited);
 *  - llama.cpp's request carries the block at the head of the first user message, so the system text
 *    it renders is the same for every chat of the assistant;
 *  - no tool search on llama.cpp: one tool set, ranked once, again when the first speed is measured
 *    or the tools the chat can use change; the block gives way to a long system prompt first;
 *  - LiteRT keeps the per-turn context on the newest message (its 0.13.1 runtime cuts system text);
 *  - the engine's usage and context size reach the context meter;
 *  - "Reading your chat…" shows while the engine reads, and always goes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OnDeviceTurnTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val model = Model(modelId = "local-3b.gguf", displayName = "Local 3B", abilities = listOf(ModelAbility.TOOL))
    private val settings = Settings().copy(
        providers = listOf(ProviderSetting.LlamaCppLocal(enabled = true, models = listOf(model))),
    )
    private val liteModel = Model(modelId = "local-2b.litertlm", displayName = "Local 2B", abilities = listOf(ModelAbility.TOOL))
    private val liteSettings = Settings().copy(
        providers = listOf(ProviderSetting.LiteRtLocal(enabled = true, models = listOf(liteModel))),
    )
    private val assistant = Assistant(streamOutput = true, reasoningLevel = ReasoningLevel.OFF, enableMemory = true)
    private val chatId = Uuid.random()
    private val contextBefore = OnDeviceFacts.contextTokens
    private val speedBefore = OnDeviceFacts.speed

    /**
     * What each memory says now, by id: the stamps the fake memory serves (none for a memory not
     * here). A memory served without a value here is stored as it was served.
     */
    private val stored = ConcurrentHashMap<Int, String>()

    /** The speed the fake engine reports for the next turn. */
    @Volatile
    private var speed = LocalSpeed(sample = null, onGpu = false)

    @Before
    fun engine() {
        OnDeviceFacts.contextTokens = { _, _, _ -> 16_384 }
        OnDeviceFacts.speed = { _, _ -> speed }
    }

    @After
    fun restore() {
        OnDeviceFacts.contextTokens = contextBefore
        OnDeviceFacts.speed = speedBefore
        OnDeviceFacts.clearContexts()
    }

    @Test
    fun `the chat's block stays put and each message keeps the memories new to it`() = runTest {
        val engine = noted()
        val loop = loopOn(engine)
        val peanuts = memory(1, "Sevda is allergic to peanuts.")
        val hikes = memory(2, "Arif hikes twice a month.")
        val knee = memory(3, "Arif's left knee hurts on long descents.")
        val trains = memory(4, "Arif prefers trains to buses.")

        var chat = loop.turn(emptyList(), "Morning!", listOf(peanuts, hikes)).first
        chat = loop.turn(chat, "Plan a walk for Saturday.", listOf(peanuts, knee)).first
        loop.turn(chat, "And how do I get there?", listOf(knee, trains))

        val blocks = engine.requests.map { systemBlock(it.messages) }
        assertNotNull(blocks.first())
        assertEquals("the block is byte-identical on every turn", 1, blocks.distinct().size)
        assertTrue(blocks.first()!!.contains("Remembered: Sevda is allergic to peanuts.; Arif hikes twice a month."))
        assertFalse("never sized by the window on the phone", engine.requests.any { it.messages.toString().contains(WINDOW_MEMORIES) })

        val second = engine.requests[1].messages
        val third = engine.requests[2].messages
        val planTurn = second.last { it.role == MessageRole.USER }
        assertTrue("the knee is new to the chat: ${planTurn.parts}", contextOf(planTurn)!!.contains("Recalled: Arif's left knee"))
        assertFalse("a memory in the block is not recalled again", contextOf(planTurn)!!.contains("peanuts"))
        assertNull("the first message had nothing new", contextOf(second.first { it.role == MessageRole.USER }))
        assertEquals(
            "the earlier message keeps the context it was sent with",
            planTurn.parts,
            third.first { it.id == planTurn.id }.parts,
        )
        val newest = contextOf(third.last { it.role == MessageRole.USER })!!
        assertTrue(newest.contains("Recalled: Arif prefers trains to buses."))
        assertFalse("each memory rides one message only", newest.contains("knee"))
    }

    @Test
    fun `llama cpp's request leads the first user message with the block, and two chats of one assistant share the system text`() = runTest {
        val engine = noted()
        val loop = loopOn(engine)
        val tools = listOf(tool("get_time_info", 100))

        val chat = loop.turn(emptyList(), "Morning!", listOf(memory(1, "Sevda is allergic to peanuts.")), tools = tools).first
        loop.turn(chat, "Plan a walk for Saturday.", listOf(memory(1, "Sevda is allergic to peanuts.")), tools = tools)
        loop.turn(emptyList(), "Hello there.", listOf(memory(4, "Arif prefers trains to buses.")), tools = tools, conversationId = Uuid.random())

        // As llama.cpp renders each request (ChatRequestMapper).
        val rendered = engine.requests.map { request ->
            val messages = JSONObject(ChatRequestMapper.toRequestJson(request.messages, request.params.tools)).getJSONArray("messages")
            (0 until messages.length()).map(messages::getJSONObject)
        }
        val systems = rendered.map { messages -> messages.first { it.getString("role") == "system" }.getString("content") }
        assertEquals("one system text for both chats and every turn", 1, systems.distinct().size)
        assertFalse("the block is not in it: ${systems.first()}", systems.first().contains("<context>"))
        assertEquals("and both chats were shown the same tools", engine.requests[0].params.tools.map(Tool::name), engine.requests[2].params.tools.map(Tool::name))

        val firstUser = rendered.map { messages -> messages.first { it.getString("role") == "user" }.getString("content") }
        val block = systemBlock(engine.requests[0].messages)!!.trim('\n')
        assertTrue("the block leads the first user message: ${firstUser[0]}", firstUser[0].startsWith("$block\n\nMorning!"))
        assertEquals("byte for byte on the next turn", firstUser[0], firstUser[1])
        assertTrue("the other chat leads with its own block: ${firstUser[2]}", firstUser[2].startsWith("<context>\n") && firstUser[2].contains("trains"))
        assertFalse(firstUser[2].contains("peanuts"))
    }

    @Test
    fun `turning memory off or someone else's turn builds the block again without his memories`() = runTest {
        val engine = noted()
        val loop = loopOn(engine)
        val peanuts = memory(1, "Sevda is allergic to peanuts.")

        var chat = loop.turn(emptyList(), "Morning!", listOf(peanuts)).first
        chat = loop.turn(chat, "Memory is off now.", emptyList(), assistant = assistant.copy(enableMemory = false)).first
        chat = loop.turn(chat, "Back on.", listOf(peanuts)).first
        // Someone else writes in his chat (a bridged chat): ChatService turns memory off for that turn.
        loop.turn(
            chat,
            "Hi, I'm his colleague.",
            emptyList(),
            assistant = assistant.copy(enableMemory = false, enableRecentChatsReference = false),
            othersTurn = true,
        )

        val blocks = engine.requests.map { systemBlock(it.messages).orEmpty() }
        assertTrue(blocks[0].contains("peanuts"))
        assertFalse("memory off: no memories in the block: ${blocks[1]}", blocks[1].contains("peanuts"))
        assertTrue("memory on again: they come back", blocks[2].contains("peanuts"))
        assertFalse("someone else's turn never sees his memories: ${blocks[3]}", blocks[3].contains("peanuts"))
    }

    @Test
    fun `a memory edited since builds the block again with its new text`() = runTest {
        val engine = noted()
        val loop = loopOn(engine)
        stored[1] = "Sevda is allergic to peanuts."

        val chat = loop.turn(emptyList(), "Morning!", listOf(memory(1, stored.getValue(1)))).first
        stored[1] = "Sevda is allergic to peanuts and sesame."
        loop.turn(chat, "What can I cook for Sevda?", listOf(memory(1, stored.getValue(1))))

        val blocks = engine.requests.map { systemBlock(it.messages).orEmpty() }
        assertFalse(blocks[0].contains("sesame"))
        assertTrue("the edited memory is in the new block: ${blocks[1]}", blocks[1].contains("peanuts and sesame"))
    }

    @Test
    fun `a deleted memory leaves the block`() = runTest {
        val engine = noted()
        val loop = loopOn(engine)
        stored[1] = "Sevda is allergic to peanuts."
        stored[2] = "Arif's old address is Lake Street 4."

        val chat = loop.turn(emptyList(), "Morning!", listOf(memory(1, stored.getValue(1)), memory(2, stored.getValue(2)))).first
        stored.remove(2)
        loop.turn(chat, "Hello again.", listOf(memory(1, stored.getValue(1))))

        val blocks = engine.requests.map { systemBlock(it.messages).orEmpty() }
        assertTrue(blocks[0].contains("Lake Street"))
        assertFalse("deleted: gone from the prompt: ${blocks[1]}", blocks[1].contains("Lake Street"))
    }

    @Test
    fun `there is no tool search on the phone, and the tool set stays from turn to turn`() = runTest {
        val engine = noted()
        val loop = loopOn(engine)
        val tools = listOf(tool("get_time_info", 100), tool("make_slides", 2_500), tool("take_note", 1_600))
        assertTrue("the assistant has tool search on", assistant.toolSearchEnabled)

        val (first, _) = loop.turn(emptyList(), "What time is it?", emptyList(), tools = tools)
        // The chat used take_note in that reply: ranked again, it would now come first.
        val used = first.last().copy(
            parts = first.last().parts + UIMessagePart.Tool(
                toolCallId = "call-1",
                toolName = "take_note",
                input = "{}",
                output = listOf(UIMessagePart.Text("saved")),
            ),
        )
        loop.turn(first.dropLast(1) + used, "Make slides about it.", emptyList(), tools = tools)

        val sets = engine.requests.map { it.params.tools.map(Tool::name) }
        assertFalse("no tool_search on the phone: ${sets.first()}", "tool_search" in sets.first())
        assertTrue("a tool outside the core set is shown: ${sets.first()}", "make_slides" in sets.first())
        assertFalse("the tool past the budget is left out: ${sets.first()}", "take_note" in sets.first())
        assertEquals("the same tools on the next turn", sets.first(), sets[1])
    }

    @Test
    fun `the first measured speed ranks the tools again once`() = runTest {
        val engine = noted()
        val loop = loopOn(engine)
        val tools = listOf(tool("get_time_info", 100), tool("make_slides", 2_500), tool("take_note", 1_600))

        var chat = loop.turn(emptyList(), "One.", emptyList(), tools = tools).first
        speed = LocalSpeed(sample = PromptSpeed(prefillTokensPerSecond = 120.0, fixedCostMs = 1_000), onGpu = false)
        chat = loop.turn(chat, "Two.", emptyList(), tools = tools).first
        // A later, slower sample would leave take_note out again: the set stays as ranked.
        speed = LocalSpeed(sample = PromptSpeed(prefillTokensPerSecond = 30.0, fixedCostMs = 1_000), onGpu = false)
        loop.turn(chat, "Three.", emptyList(), tools = tools)

        val sets = engine.requests.map { it.params.tools.map(Tool::name) }
        assertFalse("the cautious default leaves it out: ${sets[0]}", "take_note" in sets[0])
        assertTrue("the measured speed makes room: ${sets[1]}", "take_note" in sets[1])
        assertEquals("ranked once with the sample, then kept", sets[1], sets[2])
    }

    @Test
    fun `a tool turned on mid-chat appears on the next turn`() = runTest {
        val engine = noted()
        val loop = loopOn(engine)
        val time = tool("get_time_info", 100)
        val weather = tool("get_weather", 200)

        val chat = loop.turn(emptyList(), "Morning!", emptyList(), tools = listOf(time)).first
        loop.turn(chat, "Is it going to rain?", emptyList(), tools = listOf(time, weather))

        val sets = engine.requests.map { it.params.tools.map(Tool::name) }
        assertFalse(sets[0].contains("get_weather"))
        assertTrue("the new tool is shown: ${sets[1]}", sets[1].contains("get_weather"))
    }

    @Test
    fun `the memory tools and the floor stay whatever the budget`() = runTest {
        val engine = noted()
        // A slow measured CPU: the tool budget is tiny.
        speed = LocalSpeed(sample = PromptSpeed(prefillTokensPerSecond = 8.0, fixedCostMs = 1_000), onGpu = false)
        val loop = loopOn(engine, memoryTools = listOf(tool("memory_tool", 2_400), tool("memory_search", 1_200)))
        val tools = listOf(tool("get_time_info", 100), tool("ask_user", 1_100), tool("make_slides", 2_500))

        loop.turn(emptyList(), "Remember that I like tea.", emptyList(), tools = tools)

        val shown = engine.requests.single().params.tools.map(Tool::name)
        assertEquals(listOf("memory_tool", "memory_search", "get_time_info", "ask_user"), shown.filter { it != "update_plan" })
    }

    @Test
    fun `a style learned mid-chat leaves the block as it was built`() = runTest {
        val engine = noted()
        val loop = loopOn(engine)
        val peanuts = memory(1, "Sevda is allergic to peanuts.")

        // Short messages without emoji: after the fifth the tracker has a style for him.
        var chat = emptyList<UIMessage>()
        listOf("Hi.", "Plan Saturday.", "Trains or buses?", "Book it.", "Thanks.", "Next week too.").forEach { text ->
            chat = loop.turn(chat, text, listOf(peanuts)).first
        }

        val blocks = engine.requests.map { systemBlock(it.messages) }
        assertEquals("one block for the whole chat: ${blocks.distinct()}", 1, blocks.distinct().size)
        assertFalse(blocks.first()!!.contains("Communication style"))
    }

    @Test
    fun `a new tool that does not fit leaves the tool set and the block as they were`() = runTest {
        val engine = noted()
        val loop = loopOn(engine)
        val time = tool("get_time_info", 100)
        val peanuts = memory(1, "Sevda is allergic to peanuts.")

        val chat = loop.turn(emptyList(), "Morning!", listOf(peanuts), tools = listOf(time)).first
        loop.turn(
            chat,
            "Anything new?",
            listOf(peanuts, memory(2, "Arif prefers trains to buses.")),
            tools = listOf(time, tool("summarize_library", 50_000)),
        )

        val sets = engine.requests.map { it.params.tools.map(Tool::name) }
        assertEquals(sets[0], sets[1])
        val blocks = engine.requests.map { systemBlock(it.messages) }
        assertEquals("the block stays: ${blocks.distinct()}", 1, blocks.distinct().size)
        val newest = contextOf(engine.requests[1].messages.last { it.role == MessageRole.USER })!!
        assertTrue("the new memory rides the message instead: $newest", newest.contains("Arif prefers trains to buses."))
    }

    @Test
    fun `a long system prompt leaves the block the date only, and the memories ride the message`() = runTest {
        OnDeviceFacts.contextTokens = { _, _, _ -> 8_192 }
        val engine = noted()
        val loop = loopOn(engine)
        // 9,000 characters of instructions: with the tool guidance, more than the 9,360 the cold
        // prefix has (a minute's reading at the default 40 tokens a second).
        val strict = assistant.copy(systemPrompt = "Rule. ".repeat(1_500))

        loop.turn(
            emptyList(),
            "Morning!",
            listOf(memory(1, "Sevda is allergic to peanuts.")),
            tools = listOf(tool("get_time_info", 100), tool("make_slides", 1_000)),
            assistant = strict,
        )

        val request = engine.requests.single()
        val block = systemBlock(request.messages)!!
        assertFalse("no room for memories next to that prompt: $block", block.contains("peanuts"))
        assertTrue(block.contains("Today is"))
        assertEquals("only the tools always kept", listOf("get_time_info"), request.params.tools.map(Tool::name))
        val newest = contextOf(request.messages.last { it.role == MessageRole.USER })!!
        assertTrue(newest, newest.contains("Recalled: Sevda is allergic to peanuts."))
    }

    @Test
    fun `the draft plan names update_plan only when the model has it`() {
        val steps = listOf("Check the weather", "Book the train")

        assertTrue(draftPlanBlock(steps, canUpdate = true).contains("update_plan"))
        assertFalse(draftPlanBlock(steps, canUpdate = false).contains("update_plan"))
        assertTrue(draftPlanBlock(steps, canUpdate = false).endsWith("1. Check the weather\n2. Book the train"))
    }

    @Test
    fun `every user turn the app adds to a request is marked as the app's`() = runTest {
        val engine = noted()
        val loop = loopOn(engine)
        // A history that ends in the model's own words: the request asks it to carry on.
        val history = listOf(UIMessage.user("Write the packing list."), UIMessage.assistant("1. Boots"))

        loop.generateText(settings = settings, model = model, messages = history, assistant = assistant, conversationId = chatId)
            .collect { }
        // A room member's turn ends with the app's cue.
        val roomTurn = buildWireMessages(history, volatileBlock = "", roomTurnCue = "Rex asked you about the budget.")

        val stored = history.map { it.id }.toSet()
        (engine.requests.map { it.messages } + listOf(roomTurn)).forEach { request ->
            val added = request.filter { it.role == MessageRole.USER && it.id !in stored }
            assertTrue("the app added a user turn: $request", added.isNotEmpty())
            assertTrue("each one is the app's: $added", added.all { it.isSynthetic })
        }
    }

    @Test
    fun `LiteRT keeps the per-turn context on the newest message`() = runTest {
        val engine = notedOn<ProviderSetting.LiteRtLocal>()
        val loop = loopOn(engine, providerName = "local_litert")
        val tools = listOf(tool("get_time_info", 100), tool("make_slides", 2_500))

        loop.turn(
            emptyList(),
            "Morning!",
            listOf(memory(1, "Sevda is allergic to peanuts.")),
            tools = tools,
            onSettings = liteSettings,
            onModel = liteModel,
        )

        val request = engine.requests.single()
        assertNull("no block in its system text, which 0.13.1 cuts at 500 characters", systemBlock(request.messages))
        val newest = contextOf(request.messages.last { it.role == MessageRole.USER })!!
        assertTrue("the memories sized by its window, on the newest message: $newest", newest.contains(WINDOW_MEMORIES))
        assertTrue(newest.contains("Today is"))
        assertTrue("tool search as before: ${request.params.tools.map { it.name }}", request.params.tools.any { it.name == "tool_search" })
    }

    @Test
    fun `the engine's usage and context size reach the context meter`() = runTest {
        OnDeviceFacts.contextTokens = { _, _, _ -> 8_192 }
        val usage = TokenUsage(promptTokens = 6_000, completionTokens = 40, cachedTokens = 5_600, totalTokens = 6_040)
        val engine = LocalEngine<ProviderSetting.LlamaCppLocal> { replyNo ->
            scriptedChunks(UIMessage.assistant("Rain after noon.").copy(usage = usage), "local-$replyNo").forEach { emit(it) }
        }

        val (messages, failure) = loopOn(engine).turn(emptyList(), "Will it rain?", emptyList())

        assertNull("the turn ended: $failure", failure)
        val conversation = Conversation(id = chatId, assistantId = assistant.id, messageNodes = messages.map { MessageNode.of(it) })
        val window = settings.resolveContextLength(model)
        assertEquals("the context this request got from the engine", 8_192, window)
        val meter = ContextUsage.compute(promptTokens = lastAssistantInputTokens(conversation), windowTokens = window)
        assertEquals(6_000, meter?.usedTokens)
        assertEquals(73, meter?.percent)
    }

    @Test
    fun `a model on the phone answers with the engine's context, never the stored one`() {
        val sized = model.copy(contextLength = 32_768)
        val local = Settings().copy(providers = listOf(ProviderSetting.LlamaCppLocal(enabled = true, models = listOf(sized))))
        val cloudModel = Model(modelId = "cloud-large", contextLength = 128_000)
        val cloud = Settings().copy(providers = listOf(ProviderSetting.OpenAI(models = listOf(cloudModel))))

        assertNull("no request yet: the stored size is only shown", local.resolveContextLength(sized))
        OnDeviceFacts.recordContext(sized.id, 8_192)
        OnDeviceFacts.recordContext(cloudModel.id, 8_192)

        assertEquals(8_192, local.resolveContextLength(sized))
        assertEquals("a cloud model keeps its own", 128_000, cloud.resolveContextLength(cloudModel))
    }

    @Test
    fun `the reading line shows while the engine reads and goes at its first word`() = runTest {
        val status = MutableStateFlow<String?>(null)
        val engine = LocalEngine<ProviderSetting.LlamaCppLocal> {
            repeat(3) {
                delay(15_000)
                emit(StreamChunk.Heartbeat)
            }
            scriptedChunks(UIMessage.assistant("Nothing today."), "local-1").forEach { emit(it) }
        }
        val loop = loopOn(engine)

        val job = launch { loop.turn(emptyList(), "What is on today?", emptyList(), status = status) }
        advanceTimeBy(16_000)
        assertEquals(READING, status.value)
        advanceTimeBy(15_000)
        assertEquals("still reading after the second heartbeat", READING, status.value)
        advanceUntilIdle()
        job.join()

        assertNull("gone once the words came", status.value)
        assertEquals(1, engine.reads.get())
    }

    @Test
    fun `the reading line goes when the read fails`() = runTest {
        val status = MutableStateFlow<String?>(null)
        val engine = LocalEngine<ProviderSetting.LlamaCppLocal> {
            repeat(2) {
                delay(15_000)
                emit(StreamChunk.Heartbeat)
            }
            delay(1_000)
            throw IOException("llama.cpp: decode failed")
        }
        val loop = loopOn(engine)

        var failure: Throwable? = null
        val job = launch { failure = loop.turn(emptyList(), "What is on today?", emptyList(), status = status).second }
        advanceTimeBy(20_000)
        assertEquals(READING, status.value)
        advanceUntilIdle()
        job.join()

        assertTrue("the failure surfaced: $failure", failure is IOException)
        assertEquals("the first read and one retry", 2, engine.reads.get())
        assertNull("never left behind", status.value)
    }

    @Test
    fun `the reading line goes when the turn is stopped`() = runTest {
        val status = MutableStateFlow<String?>(null)
        val engine = LocalEngine<ProviderSetting.LlamaCppLocal> {
            delay(15_000)
            emit(StreamChunk.Heartbeat)
            awaitCancellation()
        }
        val loop = loopOn(engine)

        val job = launch { loop.turn(emptyList(), "What is on today?", emptyList(), status = status) }
        advanceTimeBy(16_000)
        assertEquals(READING, status.value)
        job.cancel()
        advanceUntilIdle()

        assertNull("never left behind", status.value)
    }

    private fun memory(id: Int, content: String) = MemorySnapshot(id = id, content = content)

    private fun tool(name: String, descriptionChars: Int) = Tool(
        name = name,
        description = "d".repeat(descriptionChars),
        execute = { listOf(UIMessagePart.Text("ok")) },
    )

    /** A llama.cpp engine that answers every request with a short note. */
    private fun noted() = notedOn<ProviderSetting.LlamaCppLocal>()

    /** An engine that answers every request with a short note. */
    private fun <T : ProviderSetting> notedOn() = LocalEngine<T> { replyNo ->
        scriptedChunks(UIMessage.assistant("Noted $replyNo."), "local-$replyNo").forEach { emit(it) }
    }

    /** One turn: [history] plus [text] from the owner. The conversation as last emitted, and the failure, if any. */
    private suspend fun GenerationLoop.turn(
        history: List<UIMessage>,
        text: String,
        memories: List<MemorySnapshot>,
        tools: List<Tool> = emptyList(),
        status: MutableStateFlow<String?> = MutableStateFlow(null),
        assistant: Assistant = this@OnDeviceTurnTest.assistant,
        othersTurn: Boolean = false,
        onSettings: Settings = settings,
        onModel: Model = model,
        conversationId: Uuid = chatId,
    ): Pair<List<UIMessage>, Throwable?> {
        val messages = history + UIMessage.user(text)
        var last = messages
        val failure = try {
            generateText(
                settings = onSettings,
                model = onModel,
                messages = messages,
                assistant = assistant,
                memories = memories,
                tools = tools,
                processingStatus = status,
                conversationId = conversationId,
                othersTurn = othersTurn,
            ).collect { chunk -> if (chunk is GenerationChunk.Messages) last = chunk.messages }
            null
        } catch (e: IOException) {
            e
        }
        return last to failure
    }

    /** The real loop with fake ports, its turns on this test's scheduler, [engine] under [providerName]. */
    private fun TestScope.loopOn(
        engine: LocalEngine<*>,
        providerName: String = "local_llamacpp",
        memoryTools: List<Tool> = emptyList(),
    ): GenerationLoop = GenerationLoop(
        context = context,
        agentStrings = object : AgentStrings {
            override fun retrying(retryNumber: Long, maxRetries: Int, failureReason: String) = "Retrying"
            override val planning = ""
        },
        providerManager = ProviderManager(OkHttpClient(), context).apply { registerProvider(providerName, engine) },
        json = Json { ignoreUnknownKeys = true },
        agentMemory = object : AgentMemory {
            override fun buildTools(json: Json, assistantId: Uuid, useGlobalMemory: Boolean, conversationId: String?) = memoryTools

            override suspend fun prompt(
                assistantId: Uuid,
                useGlobalMemory: Boolean,
                memories: List<MemorySnapshot>,
                contextTokens: Int?,
            ) = MemoryPromptBlock(text = "$WINDOW_MEMORIES: " + memories.joinToString("; ") { it.content }, usedIds = memories.map { it.id })

            override suspend fun sizedPrompt(
                assistantId: Uuid,
                useGlobalMemory: Boolean,
                memories: List<MemorySnapshot>,
                maxChars: Int,
                memoriesOnly: Boolean,
            ): MemoryPromptBlock {
                if (memories.isEmpty()) return MemoryPromptBlock()
                memories.forEach { stored.putIfAbsent(it.id, it.content) }
                val label = if (memoriesOnly) "Recalled" else "Remembered"
                return MemoryPromptBlock(
                    text = "$label: " + memories.joinToString("; ") { it.content },
                    usedIds = memories.map { it.id },
                    // Each memory as it was served.
                    stamps = memories.associate { it.id to it.content.hashCode() },
                )
            }

            override suspend fun servedStamps(
                assistantId: Uuid,
                useGlobalMemory: Boolean,
                ids: Collection<Int>,
                sharedPool: Boolean,
            ): Map<Int, Int> = ids.mapNotNull { id -> stored[id]?.let { id to it.hashCode() } }.toMap()

            override suspend fun markUsed(ids: List<Int>) = Unit
        },
        conversationHistory = object : ConversationHistory {
            override suspend fun recentChatsPrompt(assistantId: Uuid) = ""
        },
        agentLogSink = object : AgentLogSink {
            override fun log(entry: me.rerere.ai.logging.AILogging.Generation) = Unit
        },
        systemPromptBuilder = SystemPromptBuilder(),
        turnTelemetry = object : TurnTelemetry {
            override fun recordAttempt(
                provider: ProviderSetting,
                model: Model,
                startedAt: Long,
                firstChunkAt: Long?,
                outcome: String,
                error: Throwable?,
            ) = Unit
        },
        dispatcher = StandardTestDispatcher(testScheduler),
    )

    /** One request the engine got. */
    private class Request(val messages: List<UIMessage>, val params: TextGenerationParams)

    /** An on-device engine's stand-in: each read of its stream runs [chunks] with the request's number (1-based). */
    private class LocalEngine<T : ProviderSetting>(
        private val chunks: suspend FlowCollector<StreamChunk>.(replyNo: Int) -> Unit,
    ) : Provider<T> {
        val requests = CopyOnWriteArrayList<Request>()
        val reads = java.util.concurrent.atomic.AtomicInteger()

        override suspend fun listModels(providerSetting: T) = providerSetting.models

        override suspend fun generateText(
            providerSetting: T,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): TextGenerationResult = error("a chat turn streams")

        override suspend fun streamText(
            providerSetting: T,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): Flow<StreamChunk> {
            requests += Request(messages, params)
            val replyNo = requests.size
            return flow {
                reads.incrementAndGet()
                chunks(replyNo)
            }
        }

        override suspend fun generateImage(
            providerSetting: ProviderSetting,
            params: ImageGenerationParams,
        ): Flow<ImageGenerationItem> = error("not used")
    }

    private companion object {
        const val READING = "Reading your chat…"

        /** What the fake memory's window-sized section (the cloud path, and LiteRT's) starts with. */
        const val WINDOW_MEMORIES = "Window memories"

        /** The chat's block at the end of the system message, with its tags. */
        fun systemBlock(messages: List<UIMessage>): String? = messages
            .firstOrNull { it.role == MessageRole.SYSTEM }
            ?.parts
            ?.filterIsInstance<UIMessagePart.Text>()
            ?.lastOrNull { it.text.contains("<context>\n") }
            ?.text

        /** The context a user message carries at its head, without its tags. */
        fun contextOf(message: UIMessage): String? = message.parts
            .filterIsInstance<UIMessagePart.Text>()
            .firstOrNull { it.text.startsWith("<context>\n") }
            ?.text
            ?.removePrefix("<context>\n")
            ?.removeSuffix("\n</context>\n\n")
    }
}

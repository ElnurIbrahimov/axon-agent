package me.rerere.rikkahub.data.ai.local

import android.app.Application
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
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
import me.rerere.llamacpp.ContextPlanner
import me.rerere.rikkahub.data.ai.PlanningPass
import me.rerere.rikkahub.data.ai.memory.DayEpisode
import me.rerere.rikkahub.data.ai.memory.JournalStore
import me.rerere.rikkahub.data.ai.tools.LocalTools
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.ToolPreset
import me.rerere.rikkahub.data.ai.tools.applyToolPreset
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.lock.LockedChats
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.scriptedChunks
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What the two on-device providers (llama.cpp and LiteRT) receive for a realistic assistant over
 * three turns, and what each provider's own trimming keeps of it. The report this writes
 * (app/build/reports/local-request-report/report.md, also printed) is compared with the baseline,
 * and these targets are asserted after it is written:
 *  - the system text is byte-identical across the three turns (the engine reads it from its cache
 *    after the first turn);
 *  - llama.cpp: the chat's context block rides the system message, byte-identical across the turns
 *    and within its share of [LocalPromptBudget], and the request llama.cpp renders carries it at
 *    the head of the first user message, leaving the system text the same for every chat; with
 *    memory on, the request keeps history beyond the newest message on a 16K context, and the last
 *    turns at 8K with a measured speed;
 *  - LiteRT (0.13.1 cuts its system text) keeps its context on the newest message.
 *
 * The real ChatService builds every request (the chat-engine rig). Each local provider is a
 * recording stand-in under its runtime's registered name; the engine's context and measured speed
 * come from each [Setup] ([OnDeviceFacts] stands in). The built-in tools are the app's real
 * LocalTools for the Basic preset and the bundled skills are seeded from the app's assets, so the
 * system prompt and the tool declarations are the ones the phone would send.
 *
 * One test per setup, each with its own rig and the same seeded data. The report file holds every
 * setup measured so far in this JVM, so a run of the whole class writes them all.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalRequestReportTest {

    private var rig: ChatEngineRig? = null
    private val lockedWasLoaded = LockedChats.loaded.value
    private val lockedBefore = LockedChats.ids.value
    private val contextBefore = OnDeviceFacts.contextTokens
    private val speedBefore = OnDeviceFacts.speed

    @After
    fun tearDown() {
        rig?.close()
        if (lockedWasLoaded) LockedChats.replace(lockedBefore) else LockedChats.resetForTest()
        OnDeviceFacts.contextTokens = contextBefore
        OnDeviceFacts.speed = speedBefore
        OnDeviceFacts.clearContexts()
    }

    @Test
    fun `llama cpp receives the request a realistic assistant builds`() = measure(Setup.LLAMA_CPP_16K)

    @Test
    fun `LiteRT receives the request a realistic assistant builds`() = measure(Setup.LITERT_16K)

    @Test
    fun `llama cpp at 8K with a measured speed keeps the last turns`() = measure(Setup.LLAMA_CPP_8K_MEASURED)

    private fun measure(setup: Setup) {
        OnDeviceFacts.contextTokens = { _, _, _ -> setup.contextTokens }
        OnDeviceFacts.speed = { setting, _ -> LocalSpeed(sample = setup.sample, onGpu = setting is ProviderSetting.LiteRtLocal) }
        val scenario = runScenario(setup)
        measuredScenarios[setup] = scenario
        val report = buildReport(Setup.entries.mapNotNull { measuredScenarios[it] })
        val file = reportFile()
        file.parentFile?.mkdirs()
        file.writeText(report)
        println(report)
        println("Local request report written to ${file.absolutePath}")
        assertTargets(scenario)
    }

    /** The targets the report is held to (see the class comment). */
    private fun assertTargets(scenario: ScenarioResult) {
        val setup = scenario.setup
        val label = setup.title
        val systems = scenario.turns.map { systemText(it.request.messages) }
        assertEquals("$label: the system text changed between turns", 1, systems.distinct().size)
        val blocks = scenario.turns.map { frozenBlock(it.request.messages) }
        if (setup.engine == LocalEngine.LITERT) {
            // LiteRT 0.13.1 cuts its system text at 500 characters: its context stays on the newest message.
            assertTrue("$label: a context block in the system message: $blocks", blocks.all { it == null })
            assertTrue(
                "$label: a turn without context on its newest message",
                scenario.turns.all { contextBlock(it.request.messages) != null },
            )
            return
        }
        assertTrue("$label: no context block in the system message: $blocks", blocks.all { it != null })
        assertEquals("$label: the context block changed between turns", 1, blocks.distinct().size)
        val budget = budgetFor(setup)
        val block = blocks.first()!!
        assertTrue(
            "$label: the context block is ${block.length} chars, over its budget of ${budget.contextBlockChars}",
            block.length <= budget.contextBlockChars,
        )
        // As llama.cpp renders the request: the block leads the first user message, so the system
        // text holds none of it.
        val rendered = scenario.turns.map { turn ->
            val messages = org.json.JSONObject(ChatRequestMapper.toRequestJson(turn.request.messages, turn.request.params.tools))
                .getJSONArray("messages")
            (0 until messages.length()).map(messages::getJSONObject)
        }
        val renderedSystems = rendered.map { messages -> messages.first { it.getString("role") == "system" }.getString("content") }
        assertEquals("$label: llama.cpp's system text changed between turns", 1, renderedSystems.distinct().size)
        assertTrue("$label: the block is still in llama.cpp's system text", renderedSystems.none { "<context>" in it })
        rendered.forEach { messages ->
            val firstUser = messages.first { it.getString("role") == "user" }.getString("content")
            assertTrue(
                "$label: the first user message does not lead with the block: ${firstUser.take(200)}",
                firstUser.startsWith("<context>\n$block\n</context>\n\n"),
            )
        }
        val last = scenario.turns.last()
        val fit = llamaFit(last.request.messages, last.request.params.tools, setup.contextTokens)
        assertTrue(
            "$label: llama.cpp @${setup.contextTokens} keeps only ${fit.keptNonSystem} of ${fit.totalNonSystem} messages",
            fit.keptNonSystem >= setup.keptAtLeast,
        )
    }

    private fun runScenario(setup: Setup): ScenarioResult {
        val engine = setup.engine
        val assistantId = Uuid.random()
        val llamaCppModel = Model(
            modelId = LLAMA_CPP_MODEL_FILE,
            displayName = "Local 3B (llama.cpp)",
            abilities = listOf(ModelAbility.TOOL),
        )
        val liteRtModel = Model(
            modelId = LITERT_MODEL_FILE,
            displayName = "Local 2B (LiteRT)",
            abilities = listOf(ModelAbility.TOOL),
        )
        val chatModel = if (engine == LocalEngine.LLAMA_CPP) llamaCppModel else liteRtModel
        val rig = ChatEngineRig { s ->
            val shipped = s.assistants.firstOrNull { it.id == s.assistantId } ?: s.assistants.first()
            // A fresh id: the style samples the engine keeps per assistant are process-wide.
            val assistant = applyToolPreset(shipped, ToolPreset.Basic, hasNfc = false).copy(
                id = assistantId,
                name = ASSISTANT_NAME,
                enableMemory = true,
                useGlobalMemory = true,
                enableRecentChatsReference = true,
            )
            s.copy(
                // The rig's own provider stays in the list: the rig waits for it to be saved.
                providers = s.providers +
                    ProviderSetting.LlamaCppLocal(enabled = true, models = listOf(llamaCppModel)) +
                    ProviderSetting.LiteRtLocal(enabled = true, models = listOf(liteRtModel)),
                assistants = s.assistants + assistant,
                assistantId = assistantId,
                chatModelId = chatModel.id,
                displaySetting = s.displaySetting.copy(userNickname = OWNER_NAME),
            )
        }.also { rig = it }
        val configured = rig.settings.settingsFlow.value.assistants.first { it.id == assistantId }
        val assistantNote = "tool search ${if (configured.toolSearchEnabled) "on" else "off"}; " +
            "skills: ${configured.enabledSkills.sorted().joinToString(", ").ifEmpty { "none" }}; " +
            "tool switches: ${configured.localTools.joinToString(", ")}"
        // Every turn writes the continuity record: an in-memory store, made before the engine is used.
        rig.companionInMemory()
        val llamaCpp = CapturingLocalProvider<ProviderSetting.LlamaCppLocal>()
        val liteRt = CapturingLocalProvider<ProviderSetting.LiteRtLocal>()
        rig.koin.get<ProviderManager>().apply {
            registerProvider(LocalEngine.LLAMA_CPP.providerName, llamaCpp)
            registerProvider(LocalEngine.LITERT.providerName, liteRt)
        }
        // Recent chats list nothing until the locked-chat list is known.
        LockedChats.replace(emptySet())
        val skillsNote = seedBundledSkills(rig)
        seedAssistantData(rig, assistantId)
        val chatId = Uuid.random()
        rig.drive(timeoutMs = LONG_WAIT_MS) { rig.service.initializeConversation(chatId) }
        val toolsNote = useRealBuiltInTools(
            rig,
            ToolInvocationContext(callerAssistantId = assistantId.toString(), callerConversationId = chatId.toString()),
        )
        val provider = if (engine == LocalEngine.LLAMA_CPP) llamaCpp else liteRt
        val turns = USER_TURNS.mapIndexed { index, text -> runTurn(rig, provider, chatId, index + 1, text) }
        return ScenarioResult(
            setup = setup,
            modelFile = chatModel.modelId,
            assistantNote = assistantNote,
            toolsNote = toolsNote,
            skillsNote = skillsNote,
            turns = turns,
            uncaught = rig.uncaught.map { it.toString() },
        )
    }

    /** One user turn: send, wait for the reply and the turn's memory work, then take what the provider got. */
    private fun runTurn(
        rig: ChatEngineRig,
        provider: CapturingLocalProvider<*>,
        chatId: Uuid,
        number: Int,
        text: String,
    ): TurnCapture {
        val before = provider.requests.size
        rig.drive(timeoutMs = LONG_WAIT_MS) { rig.service.sendMessage(chatId, listOf(UIMessagePart.Text(text))) }
        rig.awaitState(chatId, timeoutMs = LONG_WAIT_MS) { chat ->
            val last = chat.currentMessages.lastOrNull()
            chat.currentMessages.count { it.role == MessageRole.USER } >= number &&
                last != null && last.role == MessageRole.ASSISTANT && last.toText().contains(REPLY_MARK)
        }
        rig.awaitIdle(chatId, timeoutMs = LONG_WAIT_MS)
        rig.awaitMemoryWork(chatId, timeoutMs = LONG_WAIT_MS)
        val during = provider.requests.toList().drop(before)
        val replies = during.filter { it.streamed }
        val main = checkNotNull(replies.firstOrNull()) {
            "turn $number: no streamed request reached the local provider (${during.size} other calls)"
        }
        return TurnCapture(number, text, main, replies.size, during.filterNot { it.streamed })
    }

    /** The bundled skills (agent-core among them), as the app seeds them at start. */
    private fun seedBundledSkills(rig: ChatEngineRig): String {
        val skills = rig.koin.get<SkillManager>()
        return try {
            rig.drive(timeoutMs = LONG_WAIT_MS) { skills.seedDefaultSkillsIfNeeded() }
            "seeded from the app's assets: " + skills.listSkills().map { it.name }.sorted().joinToString(", ")
        } catch (e: Exception) {
            println("LocalRequestReportTest: the bundled skills could not be seeded: $e")
            "not seeded ($e)"
        }
    }

    /**
     * Hands the engine the app's real LocalTools, so the request carries the declarations the
     * Basic switches really give (the rig's own source returns a fixed list).
     */
    private fun useRealBuiltInTools(rig: ChatEngineRig, context: ToolInvocationContext): String {
        fun unavailable(e: Throwable): String {
            println("LocalRequestReportTest: the app's LocalTools could not be built, measuring without them: $e")
            return "none: the app's LocalTools could not be built on the JVM ($e)"
        }
        return try {
            val real = rig.koin.get<LocalTools>()
            // Built once here, so a part of the graph the JVM cannot make fails before any turn.
            val count = real.getTools(ToolPreset.Basic.options(hasNfc = false).toList(), context).size
            rig.toolSourceOverride = real
            "the app's real LocalTools for the Basic preset ($count tools before tool search picks)"
        } catch (e: Exception) {
            unavailable(e)
        } catch (e: LinkageError) {
            unavailable(e)
        }
    }

    /** Profile, memories, journal and older chats, through the app's own stores. */
    private fun seedAssistantData(rig: ChatEngineRig, assistantId: Uuid) {
        val memories = rig.koin.get<MemoryRepository>()
        val journal = rig.koin.get<JournalStore>()
        // Robolectric may keep the files folder between tests; an earlier journal would add its calls.
        journal.dir.deleteRecursively()
        rig.drive(timeoutMs = LONG_WAIT_MS) {
            MEMORY_ROWS.forEach { memories.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, it) }
            memories.setUserProfile(MemoryRepository.GLOBAL_MEMORY_ID, USER_PROFILE)
            val today = LocalDate.now()
            JOURNAL_CALLS.forEach { call ->
                val entry = journal.addEntry(
                    statement = call.statement,
                    type = call.type,
                    category = call.category,
                    confidence = call.confidence,
                    checkBy = today.plusDays(30).toString(),
                    sourceConversationId = null,
                )
                if (entry != null && call.outcome != null) journal.setOutcome(entry.id, call.outcome)
            }
            journal.saveEpisode(
                DayEpisode(
                    date = today.minusDays(1).toString(),
                    summary = "Arif reviewed the monthly budget, baked a sourdough loaf and looked at trail options for a spring trip with Sevda.",
                    decisions = listOf("Keep the budget review on Sundays"),
                    openLoops = listOf("Book the mountain guesthouse", "Ask Sevda which weekend suits her"),
                    recurring = listOf("mountain trip"),
                ),
            )
            OLDER_CHATS.forEach { chat ->
                val at = Instant.now().minus(chat.daysAgo, ChronoUnit.DAYS)
                rig.repo.insertConversation(
                    Conversation(
                        id = Uuid.random(),
                        assistantId = assistantId,
                        title = chat.title,
                        messageNodes = listOf(
                            MessageNode.of(UIMessage.user(chat.question)),
                            MessageNode.of(UIMessage.assistant(chat.answer)),
                        ),
                        createAt = at,
                        updateAt = at,
                    ),
                )
            }
        }
    }
}

/** Every scenario measured in this JVM, so the report file holds both providers once both ran. */
private val measuredScenarios = ConcurrentHashMap<Setup, ScenarioResult>()

private enum class LocalEngine(val label: String, val providerName: String) {
    LLAMA_CPP("llama.cpp", "local_llamacpp"),
    LITERT("LiteRT", "local_litert"),
}

/**
 * One measured setup: the engine, the context it gives every request, the speed measured for it
 * (null: none yet) and how many non-system messages the last turn must keep.
 */
private enum class Setup(
    val title: String,
    val engine: LocalEngine,
    val contextTokens: Int,
    val sample: PromptSpeed?,
    val keptAtLeast: Int,
) {
    LLAMA_CPP_16K("llama.cpp", LocalEngine.LLAMA_CPP, 16_384, null, keptAtLeast = 2),
    LITERT_16K("LiteRT", LocalEngine.LITERT, 16_384, null, keptAtLeast = 0),

    /** A smaller context, read at a measured 60 tokens a second: the last turns must survive. */
    LLAMA_CPP_8K_MEASURED(
        "llama.cpp at 8K, 60 tokens a second measured",
        LocalEngine.LLAMA_CPP,
        8_192,
        PromptSpeed(prefillTokensPerSecond = 60.0, fixedCostMs = 1_500),
        keptAtLeast = 3,
    ),
}

/** One request a local provider received: the messages and every generation parameter. */
private class Captured(val streamed: Boolean, val messages: List<UIMessage>, val params: TextGenerationParams)

private class TurnCapture(
    val number: Int,
    val userText: String,
    val request: Captured,
    val streamedRequests: Int,
    val background: List<Captured>,
)

private class ScenarioResult(
    val setup: Setup,
    val modelFile: String,
    val assistantNote: String,
    val toolsNote: String,
    val skillsNote: String,
    val turns: List<TurnCapture>,
    val uncaught: List<String>,
) {
    val engine: LocalEngine get() = setup.engine
}

/**
 * Stands in for an on-device provider under its runtime's registered name. It records every
 * request and answers at once: the chat turn with a short streamed reply, a background call
 * (the planning pass, say) with NO_PLAN.
 */
private class CapturingLocalProvider<T : ProviderSetting> : Provider<T> {
    val requests = CopyOnWriteArrayList<Captured>()

    override suspend fun listModels(providerSetting: T): List<Model> = providerSetting.models

    override suspend fun generateText(
        providerSetting: T,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        requests += Captured(streamed = false, messages = messages, params = params)
        return TextGenerationResult(
            id = "local-background-${requests.size}",
            model = params.model.modelId,
            message = UIMessage.assistant(PlanningPass.NO_PLAN),
            finishReason = "stop",
        )
    }

    override suspend fun streamText(
        providerSetting: T,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> {
        requests += Captured(streamed = true, messages = messages, params = params)
        val replyNo = requests.count { it.streamed }
        val text = "$REPLY_MARK $replyNo. ${SCRIPTED_REPLIES[(replyNo - 1) % SCRIPTED_REPLIES.size]}"
        val chunks = scriptedChunks(UIMessage.assistant(text), "local-reply-$replyNo")
        return flow { chunks.forEach { emit(it) } }
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> = error("an on-device model makes no images")
}

// ---- Measures ----

/** All SYSTEM-role text as LiteRtProvider joins it (LiteRtProvider.kt:247-253). */
private fun systemText(messages: List<UIMessage>): String = messages
    .filter { it.role == MessageRole.SYSTEM }
    .map { message -> message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text } }
    .filter { it.isNotBlank() }
    .joinToString("\n\n")

/**
 * The leading block the engine puts on the newest user message (injectVolatileTail). On the phone it
 * holds only that message's own context: the memories new to the chat and this turn's notes.
 */
private fun contextBlock(messages: List<UIMessage>): String? = messages
    .lastOrNull { it.role == MessageRole.USER }
    ?.parts
    ?.filterIsInstance<UIMessagePart.Text>()
    ?.firstOrNull { it.text.startsWith("<context>\n") && it.text.endsWith("\n</context>\n\n") }
    ?.text

/** The chat's context block at the end of the system message, without its tags (LocalTurn.attach). */
private fun frozenBlock(messages: List<UIMessage>): String? = messages
    .firstOrNull { it.role == MessageRole.SYSTEM }
    ?.parts
    ?.filterIsInstance<UIMessagePart.Text>()
    ?.lastOrNull { it.text.contains("<context>\n") && it.text.endsWith("\n</context>") }
    ?.text
    ?.substringAfter("<context>\n")
    ?.removeSuffix("\n</context>")

/** The budget the engine's turns were sized with: a 16K context, no speed measured yet. */
private fun budgetFor(setup: Setup): LocalPromptBudget = LocalPromptBudget.of(
    contextTokens = setup.contextTokens,
    sample = setup.sample,
    onGpu = setup.engine == LocalEngine.LITERT,
    inputTokens = ContextPlanner.inputByteBudget(setup.contextTokens) / ContextPlanner.BYTES_PER_TOKEN,
)

private fun nonSystemChars(messages: List<UIMessage>): Int = messages
    .filter { it.role != MessageRole.SYSTEM }
    .sumOf { message -> message.parts.filterIsInstance<UIMessagePart.Text>().sumOf { it.text.length } }

/** The tool declarations as llama.cpp serialises them, for a byte-for-byte comparison. */
private fun toolsJson(tools: List<Tool>): String = ChatRequestMapper.toRequestJson(messages = emptyList(), tools = tools)

/** "byte-identical", or what changed in the tool declarations since [before]. */
private fun toolChange(before: List<Tool>, after: List<Tool>): String {
    if (toolsJson(before) == toolsJson(after)) return "byte-identical"
    val beforeNames = before.map { it.name }
    val afterNames = after.map { it.name }
    val added = afterNames - beforeNames.toSet()
    val removed = beforeNames - afterNames.toSet()
    val parts = buildList {
        if (added.isNotEmpty()) add("added ${added.joinToString(", ")}")
        if (removed.isNotEmpty()) add("removed ${removed.joinToString(", ")}")
        if (isEmpty()) add(if (beforeNames != afterNames) "same tools in a new order" else "same names, declarations changed")
    }
    return "changed: " + parts.joinToString("; ")
}

/** The lines that differ between [before] and [after], once their common head and tail are cut. */
private fun lineDiff(before: String, after: String): List<String> {
    val a = before.lines()
    val b = after.lines()
    var head = 0
    while (head < a.size && head < b.size && a[head] == b[head]) head++
    var endA = a.size
    var endB = b.size
    while (endA > head && endB > head && a[endA - 1] == b[endB - 1]) {
        endA--
        endB--
    }
    val changed = a.subList(head, endA).map { "- " + it.take(DIFF_LINE_CHARS) } +
        b.subList(head, endB).map { "+ " + it.take(DIFF_LINE_CHARS) }
    val shown = changed.take(DIFF_MAX_LINES)
    val more = if (changed.size > shown.size) listOf("… ${changed.size - shown.size} more changed lines") else emptyList()
    return listOf("@@ from line ${head + 1} @@") + shown + more
}

// ---- llama.cpp's own fit, through the module's public planner and mapper ----

private class LlamaFit(
    val inputBudget: Int,
    val reserved: Int,
    val droppedTools: Int,
    val tools: Int,
    val historyBudget: Int,
    val keptNonSystem: Int,
    val totalNonSystem: Int,
)

/** LlamaCppProvider.systemPromptBytesOf, private there (LlamaCppProvider.kt:165-170). */
private fun llamaSystemBytes(messages: List<UIMessage>): Int = messages
    .filter { it.role == MessageRole.SYSTEM }
    .flatMap { it.parts }
    .filterIsInstance<UIMessagePart.Text>()
    .sumOf { it.text.toByteArray(Charsets.UTF_8).size }

private fun llamaFit(messages: List<UIMessage>, tools: List<Tool>, nCtx: Int): LlamaFit {
    val plan = ContextPlanner.replanForRequest(nCtx, ChatRequestMapper.toolDeclarations(tools), llamaSystemBytes(messages))
    val inputBudget = ContextPlanner.inputByteBudget(nCtx)
    // LlamaCppRuntime.inputBudgetBytes: the input half less what the system prompt and kept tools reserve.
    val historyBudget = (inputBudget - plan.reservedInputBytes).coerceAtLeast(0)
    val kept = ChatRequestMapper.trimToBudget(messages, historyBudget)
    return LlamaFit(
        inputBudget = inputBudget,
        reserved = plan.reservedInputBytes,
        droppedTools = plan.droppedToolNames.size,
        tools = tools.size,
        historyBudget = historyBudget,
        keptNonSystem = kept.count { it.role != MessageRole.SYSTEM },
        totalNonSystem = messages.count { it.role != MessageRole.SYSTEM },
    )
}

// ---- LiteRT's own fit. Its budgets and renderers are private to :local-llm, so they are copied
// here from LiteRtProvider.kt and LiteRtToolBridge.kt; keep them in step with those files. ----

/** SYSTEM_MESSAGE_CHAR_BUDGET (LiteRtProvider.kt:775). */
private const val LITERT_SYSTEM_CHARS = 500

/** HISTORY_CHAR_BUDGET (LiteRtProvider.kt:778). */
private const val LITERT_HISTORY_CHARS = 3000

/** CHARS_PER_TOKEN (LiteRtProvider.kt:781). */
private const val LITERT_CHARS_PER_TOKEN = 4

private class LiteRtFit(
    val systemChars: Int,
    val systemKept: Int,
    val toolsKept: Int,
    val toolsTotal: Int,
    val toolChars: Int,
    val toolBudget: Int,
    val historyKept: Int,
    val historyTotal: Int,
    val historyChars: Int,
)

private fun liteRtFit(messages: List<UIMessage>, tools: List<Tool>, contextTokens: Int): LiteRtFit {
    // The system text is cut to its first 500 chars (LiteRtProvider.kt:254-258).
    val system = systemText(messages)
    // toolDeclarationCharBudget (LiteRtProvider.kt:796-799); a tool that does not fit is skipped
    // and the next one is still tried (LiteRtProvider.kt:278-292).
    val budget = contextTokens * LITERT_CHARS_PER_TOKEN / 2 - LITERT_SYSTEM_CHARS - LITERT_HISTORY_CHARS
    var used = 0
    var kept = 0
    tools.forEach { tool ->
        val cost = liteRtDeclaration(tool).length
        if (used + cost <= budget) {
            used += cost
            kept++
        }
    }
    // The oldest turns go until the cold render fits; the newest always stays (LiteRtProvider.kt:332-339).
    var history = messages.filter { it.role != MessageRole.SYSTEM && it.role != MessageRole.TOOL }
    val total = history.size
    var blob = liteRtColdBlob(history)
    while (blob.length > LITERT_HISTORY_CHARS && history.size > 1) {
        history = history.drop(1)
        blob = liteRtColdBlob(history)
    }
    return LiteRtFit(
        systemChars = system.length,
        systemKept = minOf(system.length, LITERT_SYSTEM_CHARS),
        toolsKept = kept,
        toolsTotal = tools.size,
        toolChars = used,
        toolBudget = budget,
        historyKept = history.size,
        historyTotal = total,
        historyChars = blob.length,
    )
}

/** LiteRtToolDeclaration.declarationJson (LiteRtToolBridge.kt:46-52 and 84-97). */
private fun liteRtDeclaration(tool: Tool): String = buildJsonObject {
    put("name", tool.name)
    put("description", tool.description)
    put(
        "parameters",
        when (val schema = tool.parameters()) {
            is InputSchema.Obj -> buildJsonObject {
                put("type", "object")
                put("properties", schema.properties)
                schema.required?.takeIf { it.isNotEmpty() }?.let { required ->
                    put("required", JsonArray(required.map { JsonPrimitive(it) }))
                }
            }
            null -> buildJsonObject {
                put("type", "object")
                put("properties", JsonObject(emptyMap()))
            }
        },
    )
}.toString()

/** renderColdBlob (LiteRtProvider.kt:666-668). */
private fun liteRtColdBlob(messages: List<UIMessage>): String =
    if (messages.size == 1) liteRtTurnText(messages[0]) else liteRtChatMl(messages)

/** renderHistoryAsChatML (LiteRtProvider.kt:670-685). */
private fun liteRtChatMl(messages: List<UIMessage>): String = buildString {
    var first = true
    for (message in messages) {
        if (message.role == MessageRole.SYSTEM || message.role == MessageRole.TOOL) continue
        if (!first) append("\n")
        first = false
        when (message.role) {
            MessageRole.USER -> append("User: ").append(liteRtTurnText(message))
            MessageRole.ASSISTANT -> append("Assistant: ").append(liteRtTurnText(message))
            else -> Unit
        }
    }
    if (isNotEmpty()) append("\nAssistant: ")
}

/** renderTurnRawText (LiteRtProvider.kt:612-643): a user turn keeps its whole text, context block included. */
private fun liteRtTurnText(message: UIMessage): String {
    if (message.role == MessageRole.USER) {
        return message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
    }
    if (message.role != MessageRole.ASSISTANT) return ""
    val out = StringBuilder()
    for (part in message.parts) {
        if (part is UIMessagePart.Text) {
            out.append(part.text)
        } else if (part is UIMessagePart.Tool) {
            out.append("<tool_call>")
            out.append("{\"name\":\"" + part.toolName + "\",\"arguments\":" + part.input.ifBlank { "{}" } + "}")
            out.append("</tool_call>")
            if (part.isExecuted) {
                val output = part.output.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
                if (output.isNotEmpty()) out.append("\n<tool_result>").append(output).append("</tool_result>")
            }
        }
    }
    return out.toString()
}

// ---- The report ----

private fun buildReport(results: List<ScenarioResult>): String = buildString {
    appendLine("# Local request report")
    appendLine()
    appendLine(
        "What the on-device providers receive for one realistic assistant over three turns, and what " +
            "each provider's own trimming keeps of it. Measured on the JVM by `LocalRequestReportTest`: " +
            "the real ChatService in the chat-engine rig, each local provider a recording stand-in, the " +
            "engine's context and measured speed as each setup says. The test holds it to targets: llama.cpp " +
            "keeps history beyond the newest message (at 16K) and the last turns (at 8K with a measured speed); the " +
            "system text and the chat's context block in it are byte-identical across the turns; the block " +
            "stays within its share of the prompt budget.",
    )
    appendLine()
    appendLine("Date: ${LocalDate.now()}")
    appendLine()
    appendLine("## Setup")
    appendLine()
    appendLine(
        "- Assistant \"$ASSISTANT_NAME\": a copy of the shipped default assistant with the Basic tool preset, " +
            "memory on and shared, recent chats on. The owner's nickname is \"$OWNER_NAME\".",
    )
    appendLine(
        "- Seeded: a user profile, ${MEMORY_ROWS.size} memory rows, ${JOURNAL_CALLS.size} journal calls " +
            "(${JOURNAL_CALLS.count { it.outcome != null }} checked) and yesterday's episode, " +
            "${OLDER_CHATS.size} older finished chats.",
    )
    appendLine("- No fast model is set: a background call that falls back to the chat model reaches the local model.")
    appendLine("- Turns:")
    USER_TURNS.forEachIndexed { index, text ->
        appendLine(
            "  ${index + 1}. \"$text\" (${wordCount(text)} words, task-shaped: ${yesNo(PlanningPass.isTaskShaped(text))})",
        )
    }
    results.forEach { appendScenario(it) }
    appendSummary(results)
}

private fun StringBuilder.appendScenario(result: ScenarioResult) {
    appendLine()
    appendLine("## ${result.setup.title} (`${result.engine.providerName}`, model `${result.modelFile}`)")
    appendLine()
    appendLine("- Assistant: ${result.assistantNote}")
    appendLine("- Built-in tools: ${result.toolsNote}")
    appendLine("- Bundled skills: ${result.skillsNote}")
    if (result.uncaught.isNotEmpty()) {
        appendLine("- Failures that reached the app scope: ${result.uncaught.size} (first: ${result.uncaught.first().take(200)})")
    }
    appendLine("- Tools on turn 1, by declaration bytes: ${toolList(result.turns.first().request.params.tools)}")
    result.turns.forEachIndexed { index, turn -> appendTurn(result.setup, turn, result.turns.getOrNull(index - 1)) }
}

private fun StringBuilder.appendTurn(setup: Setup, turn: TurnCapture, previous: TurnCapture?) {
    val engine = setup.engine
    val messages = turn.request.messages
    val params = turn.request.params
    val system = systemText(messages)
    val previousSystem = previous?.let { systemText(it.request.messages) }
    appendLine()
    appendLine("### Turn ${turn.number}: \"${turn.userText}\"")
    appendLine()
    appendLine("| Measure | Value |")
    appendLine("|---|---|")
    appendLine("| Messages | ${messages.size} (${messages.count { it.role == MessageRole.SYSTEM }} system) |")
    appendLine("| System text | ${n(system.length)} chars, ${n(utf8(system))} UTF-8 bytes, sha256 `${sha12(system)}` |")
    val systemChange = when {
        previousSystem == null -> "first turn"
        previousSystem == system -> "byte-identical"
        else -> "changed (diff below)"
    }
    appendLine("| System text vs the turn before | $systemChange |")
    appendLine(
        "| Tools | ${params.tools.size} tools, " +
            "${n(ChatRequestMapper.toolDeclarations(params.tools).sumOf { it.jsonBytes })} declaration bytes |",
    )
    appendLine("| Tool declarations vs the turn before | ${previous?.let { toolChange(it.request.params.tools, params.tools) } ?: "first turn"} |")
    val block = frozenBlock(messages)
    val previousBlock = previous?.let { frozenBlock(it.request.messages) }
    appendLine(
        "| Context block in the system message | ${block?.let { "${n(it.length)} chars (budget ${n(budgetFor(setup).contextBlockChars)})" } ?: "none"}" +
            "${if (previous == null) "" else if (previousBlock == block) ", byte-identical to the turn before" else ", changed"} |",
    )
    appendLine("| `<context>` block on the newest user message | ${contextBlock(messages)?.let { "${n(it.length)} chars" } ?: "none"} |")
    appendLine("| Non-system text (block included) | ${n(nonSystemChars(messages))} chars |")
    appendLine(
        "| reasoningLevel / maxTokens / temperature / topP | " +
            "${params.reasoningLevel} / ${params.maxTokens} / ${params.temperature} / ${params.topP} |",
    )
    appendLine("| Streamed requests this turn | ${turn.streamedRequests} |")
    appendLine("| Other calls to the local model this turn | ${backgroundSummary(turn.background)} |")
    if (previous != null && previousSystem != null && previousSystem != system) {
        appendLine()
        appendLine("System text change since turn ${previous.number}:")
        appendLine()
        appendLine("```diff")
        lineDiff(previousSystem, system).forEach { appendLine(it) }
        appendLine("```")
    }
    appendLine()
    when (engine) {
        LocalEngine.LLAMA_CPP -> {
            appendLine("llama.cpp's own trimming (ContextPlanner.replanForRequest, then ChatRequestMapper.trimToBudget):")
            appendLine()
            appendLine("| nCtx | input budget (bytes) | system + kept tools (bytes) | tools dropped | history budget (bytes) | non-system messages kept |")
            appendLine("|---|---|---|---|---|---|")
            LLAMA_CPP_CONTEXTS.forEach { nCtx ->
                val fit = llamaFit(messages, params.tools, nCtx)
                appendLine(
                    "| $nCtx | ${n(fit.inputBudget)} | ${n(fit.reserved)} | ${fit.droppedTools} of ${fit.tools} | " +
                        "${n(fit.historyBudget)} | ${fit.keptNonSystem} of ${fit.totalNonSystem} |",
                )
            }
        }
        LocalEngine.LITERT -> {
            appendLine("LiteRT's own trimming (copied from LiteRtProvider, whose budgets are private):")
            appendLine()
            appendLine("| context (tokens) | system chars kept | tools kept | tool chars used (budget) | history messages kept | history chars sent |")
            appendLine("|---|---|---|---|---|---|")
            LITERT_CONTEXTS.forEach { contextTokens ->
                val fit = liteRtFit(messages, params.tools, contextTokens)
                appendLine(
                    "| $contextTokens | ${n(fit.systemKept)} of ${n(fit.systemChars)} | ${fit.toolsKept} of ${fit.toolsTotal} | " +
                        "${n(fit.toolChars)} (${n(fit.toolBudget)}) | ${fit.historyKept} of ${fit.historyTotal} | ${n(fit.historyChars)} |",
                )
            }
        }
    }
}

private fun StringBuilder.appendSummary(results: List<ScenarioResult>) {
    appendLine()
    appendLine("## Summary")
    appendLine()
    results.forEach { result ->
        val label = result.setup.title
        val systems = result.turns.map { systemText(it.request.messages) }
        val last = result.turns.last()
        val lastMessages = last.request.messages
        val lastTools = last.request.params.tools
        appendLine(
            "- $label: system text ${n(systems.last().length)} chars on turn ${last.number}; " +
                "byte-identical across the ${systems.size} turns: ${yesNo(systems.distinct().size == 1)}.",
        )
        appendLine(
            "- $label: ${lastTools.size} tools on turn ${last.number}, " +
                "${n(ChatRequestMapper.toolDeclarations(lastTools).sumOf { it.jsonBytes })} declaration bytes.",
        )
        val blocks = result.turns.map { frozenBlock(it.request.messages) }
        if (result.engine == LocalEngine.LLAMA_CPP) {
            appendLine(
                "- $label: context block in the system message " +
                    blocks.joinToString(" / ") { block -> block?.let { n(it.length) } ?: "none" } +
                    " chars on turns 1-${result.turns.size} (budget ${n(budgetFor(result.setup).contextBlockChars)}); " +
                    "byte-identical across the turns: ${yesNo(blocks.all { it != null } && blocks.distinct().size == 1)}.",
            )
        }
        appendLine(
            "- $label: `<context>` block on the newest message " +
                result.turns.joinToString(" / ") { turn -> contextBlock(turn.request.messages)?.let { n(it.length) } ?: "none" } +
                " chars on turns 1-${result.turns.size}.",
        )
        when (result.engine) {
            LocalEngine.LLAMA_CPP -> LLAMA_CPP_CONTEXTS.forEach { nCtx ->
                val fit = llamaFit(lastMessages, lastTools, nCtx)
                appendLine(
                    "- llama.cpp @$nCtx on turn ${last.number}: drops ${fit.droppedTools} of ${fit.tools} tools " +
                        "and keeps ${fit.keptNonSystem} of ${fit.totalNonSystem} non-system messages.",
                )
            }
            LocalEngine.LITERT -> LITERT_CONTEXTS.forEach { contextTokens ->
                val fit = liteRtFit(lastMessages, lastTools, contextTokens)
                appendLine(
                    "- LiteRT @$contextTokens on turn ${last.number}: keeps ${n(fit.systemKept)} of ${n(fit.systemChars)} " +
                        "system chars, ${fit.toolsKept} of ${fit.toolsTotal} tools and ${fit.historyKept} of " +
                        "${fit.historyTotal} history messages (memory on).",
                )
            }
        }
        result.turns.filter { it.background.isNotEmpty() }.forEach { turn ->
            appendLine(
                "- $label: turn ${turn.number} also made ${turn.background.size} other call(s) to the local model: " +
                    "${backgroundSummary(turn.background)}.",
            )
        }
    }
}

private fun toolList(tools: List<Tool>): String =
    if (tools.isEmpty()) {
        "none"
    } else {
        ChatRequestMapper.toolDeclarations(tools)
            .sortedByDescending { it.jsonBytes }
            .joinToString(", ") { "`${it.name}` ${n(it.jsonBytes)}" }
    }

private fun backgroundSummary(calls: List<Captured>): String =
    if (calls.isEmpty()) {
        "none"
    } else {
        calls.joinToString("; ") { call ->
            val prompt = call.messages.joinToString("\n") { it.toText() }
            val head = prompt.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim().take(60)
            "\"${head.replace("|", "\\|")}\" (${n(prompt.length)} chars)"
        }
    }

private fun reportFile(): File {
    var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
    while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
    // The app module's build folder, whether Gradle runs the test from app/ or from the root.
    val build = if (dir != null) File(dir, "app/build") else File("build")
    return File(build, "reports/local-request-report/report.md")
}

private fun n(value: Int): String = "%,d".format(Locale.US, value)

private fun yesNo(value: Boolean): String = if (value) "yes" else "no"

private fun utf8(text: String): Int = text.toByteArray(Charsets.UTF_8).size

private fun sha12(text: String): String = MessageDigest.getInstance("SHA-256")
    .digest(text.toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }
    .take(12)

private fun wordCount(text: String): Int = text.trim().split(Regex("\\s+")).count { it.isNotBlank() }

// ---- The scenario (invented people only) ----

private const val ASSISTANT_NAME = "Mira"
private const val OWNER_NAME = "Arif"
private const val LLAMA_CPP_MODEL_FILE = "local-3b-instruct-q4_k_m.gguf"
private const val LITERT_MODEL_FILE = "local-2b-it.litertlm"
private const val LONG_WAIT_MS = 60_000L

private const val DIFF_LINE_CHARS = 160
private const val DIFF_MAX_LINES = 24
private val LLAMA_CPP_CONTEXTS = listOf(4096, 8192, 16384)
private val LITERT_CONTEXTS = listOf(4096, 16384)

/** Every scripted reply starts with this, so a turn's wait can tell its reply has arrived. */
private const val REPLY_MARK = "Local reply"

private val SCRIPTED_REPLIES = listOf(
    "Rain is likely on Saturday afternoon; Sunday looks dry.",
    "Day one: drive up and settle in. Day two: the long ridge walk. Day three: a short loop, then home. " +
        "Pack layers, poles and the first aid kit.",
    "Sevda is allergic to peanuts, so leave the trail mix with nuts at home.",
)

/** Three turns; the second is long enough to count as task-shaped (12 words or more). */
private val USER_TURNS = listOf(
    "Morning! Is it going to rain this weekend?",
    "Can you help me plan a three-day trip to the mountains next month with my sister, " +
        "including a rough budget and a packing list?",
    "Thanks. Remind me what Sevda is allergic to?",
)

private const val USER_PROFILE =
    "Arif is a civil engineer in his thirties who inspects bridges. He lives in a flat with a small balcony " +
        "garden, hikes twice a month, bakes sourdough and plays chess online in the evenings. He likes short, " +
        "practical answers in metric units. Family: his sister Sevda (allergic to peanuts) and his mother, " +
        "who calls on Sunday evenings."

private val MEMORY_ROWS = listOf(
    "Arif drinks black tea without sugar in the morning.",
    "Arif's sister Sevda is allergic to peanuts.",
    "Arif works as a civil engineer and inspects bridges.",
    "Arif prefers short answers with a clear next step.",
    "Arif is learning to bake sourdough bread.",
    "Arif's sourdough starter is called Bubbles.",
    "Arif goes hiking about twice a month.",
    "Arif drives a ten-year-old silver hatchback.",
    "Arif's car is due for an oil change in March.",
    "Arif's colleague Tural shares rides to the site on Mondays.",
    "Arif's friend Nigar runs a small bookshop.",
    "Arif reads mostly history and science fiction.",
    "Arif tries to sleep before midnight on weekdays.",
    "Arif dislikes very spicy food.",
    "Arif's favourite dish is lentil soup.",
    "Arif updates his budget spreadsheet every Sunday.",
    "Arif saves a fixed share of his salary each month.",
    "Arif wants to visit the mountains with Sevda this spring.",
    "Arif's left knee hurts on long downhill walks.",
    "Arif uses trekking poles on steep trails.",
    "Arif uses a mid-range Android phone.",
    "Arif backs up his photos to a home server.",
    "Arif plays chess online in the evenings.",
    "Arif's online chess rating is around 1500.",
    "Arif is studying for a structural safety certificate.",
    "Arif's certificate exam is in June.",
    "Arif likes podcasts about city planning.",
    "Arif waters the balcony plants on Wednesdays and Saturdays.",
    "Arif grows basil and cherry tomatoes on the balcony.",
    "Arif's mother calls every Sunday evening.",
    "Arif eats vegetarian on weekdays.",
    "Arif avoids coffee after four in the afternoon.",
    "Arif goes to the gym on Tuesdays and Thursdays.",
    "Arif prefers trains to buses for long trips.",
    "Arif's passport expires next year.",
    "Arif speaks English and Russian at work.",
    "Arif wants to learn basic Spanish.",
    "Arif's neighbour Kamala looks after his plants when he travels.",
    "Arif pays rent on the fifth of each month.",
    "Arif is saving for a new laptop.",
    "Arif plans trips with a checklist.",
    "Sevda gets carsick on winding roads.",
    "Arif's sleeping bag is rated to minus five degrees.",
    "Arif has a small two-person tent.",
    "Arif prefers metric units.",
    "Arif's work day starts at eight in the morning.",
    "Arif keeps a first aid kit in the car.",
    "Arif's last mountain trip was in October.",
)

private class JournalCall(
    val statement: String,
    val type: String,
    val category: String,
    val confidence: Double?,
    val outcome: String?,
)

private val JOURNAL_CALLS = listOf(
    JournalCall("Taking the train to the spring conference instead of driving", "decision", "travel", 0.8, "right"),
    JournalCall("Going to bed by eleven will fix the afternoon slump", "prediction", "health", 0.7, "partly"),
    JournalCall("The certificate study plan will take six weeks", "prediction", "work", 0.6, "wrong"),
    JournalCall("Buying trekking poles before the next hike", "decision", "hobbies", 0.9, "right"),
    JournalCall("Moving the budget review to Sunday mornings", "decision", "money", null, null),
)

private class OlderChat(val title: String, val question: String, val answer: String, val daysAgo: Long)

private val OLDER_CHATS = listOf(
    OlderChat(
        "Sourdough starter in a cold kitchen",
        "How often should I feed my starter when the kitchen is cold?",
        "Once a day is enough below 20 degrees; feed it twice on the day before you bake.",
        1,
    ),
    OlderChat(
        "Budget sheet formula",
        "Which formula sums only this month's rows in my budget sheet?",
        "Use SUMIFS with the first and last day of the month as the date limits.",
        3,
    ),
    OlderChat(
        "Knee-friendly hiking routes",
        "Any trails near the city with gentle descents?",
        "The ridge loop climbs steeply but comes down on a long, gentle forest path.",
        6,
    ),
)

package me.rerere.rikkahub.data.ai

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import me.rerere.ai.agent.ports.AgentLogSink
import me.rerere.ai.agent.ports.AgentMemory
import me.rerere.ai.agent.ports.AgentStrings
import me.rerere.ai.agent.ports.ConversationHistory
import me.rerere.ai.agent.ports.MemoryPromptBlock
import me.rerere.ai.agent.ports.MemorySnapshot
import me.rerere.ai.agent.ports.TurnTelemetry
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
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import okhttp3.OkHttpClient
import kotlin.uuid.Uuid

/**
 * Drives [GenerationLoop.generateText] on the JVM (docs/references/generation-loop-test-harness.md):
 * the loop's collaborators are fakes and the model is a [ScriptedProvider] that answers each request
 * with the next scripted message, so a whole turn - tool calls, approvals, denials - runs with no I/O.
 *
 * With [stream] the loop takes the streaming path (the app default) and each reply arrives as
 * stream chunks; a reply's [UIMessage.usage] becomes its Usage chunk.
 */
internal class GenerationLoopHarness(
    context: Context,
    replies: List<UIMessage>,
    stream: Boolean = false,
    /** Memory ids the memory block "carries" each step; non-empty turns memory on. */
    memoryUsedIds: List<Int> = emptyList(),
    /** The assistant's hard token cap for the conversation; null for none. */
    tokenBudgetHardCap: Int? = null,
    /** The provider's address: a private one makes it a model on his own network ([runsLocally]). */
    baseUrl: String = "https://api.openai.com/v1",
) {

    /** Every id the loop stamped as used, in order. */
    val markedUsed = mutableListOf<Int>()

    /** How many times the loop asked for the memory block. */
    var memoryPromptCalls = 0

    val provider = ScriptedProvider(replies)
    val model = Model(modelId = "scripted-model", abilities = listOf(ModelAbility.TOOL))
    private val providerSetting = ProviderSetting.OpenAI(models = listOf(model), baseUrl = baseUrl)
    val settings = Settings().copy(providers = listOf(providerSetting))
    val assistant = Assistant(
        streamOutput = stream,
        enableMemory = memoryUsedIds.isNotEmpty(),
        tokenBudgetHardCap = tokenBudgetHardCap,
    )

    private val providerManager = ProviderManager(OkHttpClient(), context).apply {
        registerProvider("openai", provider)
    }

    val loop = GenerationLoop(
        context = context,
        agentStrings = object : AgentStrings {
            override fun retrying(retryNumber: Long, maxRetries: Int, failureReason: String) = ""
            override val planning = ""
        },
        providerManager = providerManager,
        json = Json { ignoreUnknownKeys = true },
        agentMemory = object : AgentMemory {
            override fun buildTools(json: Json, assistantId: Uuid, useGlobalMemory: Boolean, conversationId: String?) =
                emptyList<Tool>()
            override suspend fun prompt(
                assistantId: Uuid,
                useGlobalMemory: Boolean,
                memories: List<MemorySnapshot>,
                contextTokens: Int?,
            ): MemoryPromptBlock {
                memoryPromptCalls++
                return MemoryPromptBlock(text = if (memoryUsedIds.isEmpty()) "" else "Memories", usedIds = memoryUsedIds)
            }
            override suspend fun markUsed(ids: List<Int>) {
                markedUsed += ids
            }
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
    )

    /**
     * Runs one turn that may fail (e.g. the script runs out mid-turn) and returns the conversation
     * as the loop last emitted it together with the failure, if any.
     */
    suspend fun runToFailure(
        messages: List<UIMessage>,
        tools: List<Tool>,
        isToolAutoApproved: suspend (String) -> Boolean = { false },
    ): Pair<List<UIMessage>, Throwable?> {
        var last = messages
        val failure = runCatching {
            loop.generateText(
                settings = settings,
                model = model,
                messages = messages,
                assistant = assistant,
                tools = tools,
                isToolAutoApproved = { name, _, _ -> isToolAutoApproved(name) },
                isHeadlessPerCallConsentBlock = { _, _ -> false },
            ).collect { chunk -> if (chunk is GenerationChunk.Messages) last = chunk.messages }
        }.exceptionOrNull()
        return last to failure
    }

    /** Runs one turn and returns the conversation as the loop last emitted it. */
    suspend fun run(
        messages: List<UIMessage>,
        tools: List<Tool>,
        isToolAutoApproved: suspend (String) -> Boolean = { false },
        isHeadlessPerCallConsentBlock: suspend (String, String) -> Boolean = { _, _ -> false },
        ephemeral: Boolean = false,
        /** The full hook, when a test needs to see whether a task grant was suspended. */
        autoApprove: (suspend (String, Boolean) -> Boolean)? = null,
        continueReply: Boolean = false,
        /** Rooms: the member's view, cue and guard rails; null for a 1:1 turn. */
        room: RoomPromptContext? = null,
        /** The mid-turn compaction hook (ChatService passes auto-compaction here). */
        onAfterToolExecution: suspend (List<UIMessage>) -> List<UIMessage>? = { null },
        /** The hook with YOLO's tripwire too (name, grant suspended, tripwire); wins over [autoApprove]. */
        autoApproveWithTripwire: (suspend (String, Boolean, Boolean) -> Boolean)? = null,
        /** C1: the live per-host task grant for this host, if any. */
        hostGrantLive: (String) -> me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.HostGrant? = { null },
        /** Fix round 2: called when a grant is found paused for good. */
        pauseHostGrant: (String) -> Unit = {},
        /** Wave 1, B1: a not-present turn's Termux shells and ssh park (ChatService: shellParksWhenAway). */
        parksWhenAway: suspend (String) -> Boolean = { false },
        /** A personal read in a turn he is not present for (ChatService: personalReadRefused). */
        refusesPersonalRead: suspend (String, String) -> Boolean = { _, _ -> false },
        /** Wave 2 (W m1): the turn's shared clock, as ChatService passes it across retries. */
        turnClock: TurnClock? = null,
        /** What a screen call would press (name, input, cautious); the real probe reads no screen on the JVM. */
        probeTarget: (String, JsonElement, Boolean) -> me.rerere.rikkahub.data.ai.tools.SensitiveTargets.Target? = { _, _, _ -> null },
        /** Someone other than the owner started the turn: only his safe list. */
        othersTurn: Boolean = false,
        /** What a call refused in such a turn is told. */
        othersRefusal: String = me.rerere.rikkahub.data.ai.tools.OTHERS_REFUSAL,
        /** Tokens the conversation spent outside [messages], counted by the hard cap. */
        tokenBudgetBaseline: Long = 0L,
    ): List<UIMessage> = loop.generateText(
        settings = settings,
        model = model,
        messages = messages,
        assistant = assistant,
        tools = tools,
        isToolAutoApproved = autoApproveWithTripwire ?: { name, suspended, _ ->
            val hook = autoApprove
            if (hook != null) hook(name, suspended) else isToolAutoApproved(name)
        },
        isHeadlessPerCallConsentBlock = isHeadlessPerCallConsentBlock,
        hostGrantLive = hostGrantLive,
        pauseHostGrant = pauseHostGrant,
        parksWhenAway = parksWhenAway,
        refusesPersonalRead = refusesPersonalRead,
        ephemeral = ephemeral,
        continueReply = continueReply,
        room = room,
        onAfterToolExecution = onAfterToolExecution,
        turnClock = turnClock,
        probeTarget = { name, input, cautious -> probeTarget(name, input, cautious) },
        othersTurn = othersTurn,
        othersRefusal = othersRefusal,
        tokenBudgetBaseline = tokenBudgetBaseline,
    ).toList().filterIsInstance<GenerationChunk.Messages>().last().messages

    companion object {
        fun toolCall(id: String, name: String, input: String) = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool(toolCallId = id, toolName = name, input = input)),
        )

        fun text(text: String) = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)))

        /** A tool that records every input it runs with. */
        fun recordingTool(name: String, needsApproval: Boolean = false, calls: MutableList<String>) = Tool(
            name = name,
            description = "test tool",
            needsApproval = { needsApproval },
            execute = { input: JsonElement ->
                calls += input.toString()
                listOf(UIMessagePart.Text("ran $name"))
            },
        )
    }
}

/** Answers each model request with the next scripted reply; records what it was sent. */
internal class ScriptedProvider(replies: List<UIMessage>) : Provider<ProviderSetting.OpenAI> {
    private val queue = ArrayDeque(replies)
    val requests = mutableListOf<List<UIMessage>>()
    /** The provider cache key each request carried. */
    val sessionIds = mutableListOf<String?>()
    /** The tools each request carried, by name. */
    val toolNames = mutableListOf<List<String>>()

    /**
     * A failure the provider throws instead of answering, by request number (1 = the first
     * request). A failed request uses up no scripted reply.
     */
    val failures = mutableMapOf<Int, Throwable>()

    override suspend fun listModels(providerSetting: ProviderSetting.OpenAI) = emptyList<Model>()

    override suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        requests += messages
        sessionIds += params.sessionId
        toolNames += params.tools.map { it.name }
        failures[requests.size]?.let { throw it }
        val reply = queue.removeFirstOrNull() ?: error("the script ran out after ${requests.size - 1} replies")
        val callsTool = reply.parts.any { it is UIMessagePart.Tool }
        return TextGenerationResult(
            id = "reply-${requests.size}",
            model = params.model.modelId,
            message = reply,
            finishReason = reply.finishReason ?: if (callsTool) "tool_calls" else "stop",
        )
    }

    /**
     * The same reply as chunks: text in two deltas, each tool call's arguments split across two
     * ToolCallDeltas, then the reply's usage (when set) and Finish.
     */
    override suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> {
        requests += messages
        sessionIds += params.sessionId
        toolNames += params.tools.map { it.name }
        failures[requests.size]?.let { throw it }
        val reply = queue.removeFirstOrNull() ?: error("the script ran out after ${requests.size - 1} replies")
        val chunks = me.rerere.rikkahub.testsupport.chat.scriptedChunks(reply, "reply-${requests.size}")
        return chunks.asFlow()
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> = error("not used")
}

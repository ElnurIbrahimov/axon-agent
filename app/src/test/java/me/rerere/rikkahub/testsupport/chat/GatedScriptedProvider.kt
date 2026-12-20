package me.rerere.rikkahub.testsupport.chat

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/**
 * A reply as stream chunks: each text split into two deltas, each tool call's arguments into two
 * ToolCallDeltas, then the usage (when set) and Finish. Shared by [GatedScriptedProvider] and the
 * GenerationLoop harness.
 */
internal fun scriptedChunks(reply: UIMessage, replyId: String): List<StreamChunk> = buildList {
    reply.parts.forEachIndexed { index, part ->
        when (part) {
            is UIMessagePart.Text -> {
                val id = "$replyId-text-$index"
                val half = part.text.length / 2
                add(StreamChunk.TextStart(id))
                add(StreamChunk.TextDelta(id, part.text.substring(0, half)))
                add(StreamChunk.TextDelta(id, part.text.substring(half)))
                add(StreamChunk.TextEnd(id))
            }
            is UIMessagePart.Reasoning -> {
                val id = "$replyId-reasoning-$index"
                add(StreamChunk.ReasoningStart(id))
                add(StreamChunk.ReasoningDelta(id, part.reasoning))
                add(StreamChunk.ReasoningEnd(id))
            }
            is UIMessagePart.Tool -> {
                val half = part.input.length / 2
                add(StreamChunk.ToolCallStart(part.toolCallId, part.toolName))
                add(StreamChunk.ToolCallDelta(part.toolCallId, inputDelta = part.input.substring(0, half)))
                add(StreamChunk.ToolCallDelta(part.toolCallId, inputDelta = part.input.substring(half)))
                add(StreamChunk.ToolCallEnd(part.toolCallId))
            }
            else -> error("scripted replies stream text, thinking and tool calls only, not $part")
        }
    }
    reply.usage?.let { add(StreamChunk.Usage(it)) }
    val callsTool = reply.parts.any { it is UIMessagePart.Tool }
    add(StreamChunk.Finish(finishReason = reply.finishReason ?: if (callsTool) "tool_calls" else "stop", responseId = replyId))
}

/**
 * The chat-engine rig's model: one script per model id (a room uses one model per member). A step
 * can pause after a given chunk until the test releases it, so a test can act while a reply is
 * half written ("stop now", "edit now", "the split check runs now").
 */
internal class GatedScriptedProvider : Provider<ProviderSetting.OpenAI> {

    sealed interface Step {
        /**
         * [failAfterChunk]: the stream breaks after that chunk (a provider error mid-reply), with
         * [failure] when set (an IOException is a dropped connection).
         * [breakFirstRead]: the first read of the stream breaks with it right after the opening
         * chunk, before anything meaningful arrived, so the loop retries the same request; the
         * retry reads the whole reply.
         */
        data class Reply(
            val message: UIMessage,
            val pauseAfterChunk: Int? = null,
            val failAfterChunk: Int? = null,
            val failure: Throwable? = null,
            val breakFirstRead: Throwable? = null,
        ) : Step
        data class Fail(val error: Throwable) : Step
    }

    /** Opened when the paused reply reached its chunk; the reply goes on after [release]. */
    class Gate {
        internal val reached = CompletableDeferred<Unit>()
        internal val released = CompletableDeferred<Unit>()
        fun release() {
            released.complete(Unit)
        }
    }

    data class Recorded(
        val modelId: String,
        val messages: List<UIMessage>,
        val streamed: Boolean,
        /** How hard the request asked the model to think. */
        val reasoningLevel: ReasoningLevel? = null,
        /** The tools the request carried, by name. */
        val toolNames: List<String> = emptyList(),
        /** The provider's own built-in tools the request's model carried (search, image generation…). */
        val builtInTools: Set<me.rerere.ai.provider.BuiltInTools> = emptySet(),
        /** The request headers it carried (the assistant's, a crew lead's, the model's). */
        val headers: List<me.rerere.ai.provider.CustomHeader> = emptyList(),
    )

    private val scripts = ConcurrentHashMap<String, ArrayDeque<Step>>()
    private val gates = ConcurrentHashMap<Pair<String, Int>, Gate>()
    private val replyCounts = ConcurrentHashMap<String, Int>()
    private val routes = ArrayDeque<String>()

    /** Every request, in order, with what it carried (the room router's calls are kept in [routerPrompts]). */
    val requests = CopyOnWriteArrayList<Recorded>()

    /**
     * Every prompt of a room's router call (RoomRouter), in order. They are answered from [route]
     * and kept apart from [requests] and the members' scripts, so a scenario scripts its members
     * as before and their reply numbers stay the same.
     */
    val routerPrompts = CopyOnWriteArrayList<String>()

    /** What the room's router answers next, one answer per call; with none left it reads nobody in particular. */
    fun route(vararg answers: String) {
        synchronized(routes) { routes.addAll(answers) }
    }

    /** The usage each router answer reports (null: none), for a scenario that checks what the call costs. */
    @Volatile var routeUsage: TokenUsage? = null

    /**
     * The model's window, in characters of text, thinking, call arguments and results: a streamed
     * request longer than this is refused as too long (as a provider refuses one over its window)
     * before it takes a scripted reply. Null: no limit.
     */
    @Volatile var maxRequestChars: Int? = null

    /** Requests refused by [maxRequestChars]. */
    val refusedTooLong = java.util.concurrent.atomic.AtomicInteger()

    private fun requestChars(messages: List<UIMessage>): Int = messages.sumOf { message ->
        message.parts.sumOf { part ->
            when (part) {
                is UIMessagePart.Text -> part.text.length
                is UIMessagePart.Reasoning -> part.reasoning.length
                is UIMessagePart.Tool -> part.input.length + part.output.sumOf { (it as? UIMessagePart.Text)?.text?.length ?: 0 }
                else -> 0
            }
        }
    }

    /** "modelId#replyNo" of every paused reply that was cancelled while it waited. */
    val cancelled = CopyOnWriteArrayList<String>()

    /** How long a paused reply takes to stop once cancelled (a command's grace period, a slow tool). */
    @Volatile var stopDelayMs: Long = 0

    /** "modelId#replyNo" of every cancelled paused reply whose stop has finished. */
    val stopped = CopyOnWriteArrayList<String>()

    private suspend fun pause(modelId: String, replyNo: Int) {
        val gate = gate(modelId, replyNo)
        gate.reached.complete(Unit)
        try {
            gate.released.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            cancelled += "$modelId#$replyNo"
            if (stopDelayMs > 0) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { kotlinx.coroutines.delay(stopDelayMs) }
            stopped += "$modelId#$replyNo"
            throw e
        }
    }

    fun script(modelId: String, vararg steps: Step) {
        synchronized(scripts) { scripts.getOrPut(modelId) { ArrayDeque() }.addAll(steps) }
    }

    /** The gate of [modelId]'s [replyNo]-th reply (1-based). */
    fun gate(modelId: String, replyNo: Int): Gate = gates.getOrPut(modelId to replyNo) { Gate() }

    private fun next(
        modelId: String,
        messages: List<UIMessage>,
        streamed: Boolean,
        reasoningLevel: ReasoningLevel? = null,
        toolNames: List<String> = emptyList(),
        builtInTools: Set<me.rerere.ai.provider.BuiltInTools> = emptySet(),
        headers: List<me.rerere.ai.provider.CustomHeader> = emptyList(),
    ): Pair<Step, Int> {
        requests += Recorded(modelId, messages, streamed, reasoningLevel, toolNames, builtInTools, headers)
        val replyNo = replyCounts.merge(modelId, 1, Int::plus)!!
        val step = synchronized(scripts) { scripts[modelId]?.removeFirstOrNull() }
            ?: error("the script for $modelId ran out at reply $replyNo")
        return step to replyNo
    }

    override suspend fun listModels(providerSetting: ProviderSetting.OpenAI) = emptyList<Model>()

    override suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        val prompt = messages.singleOrNull()?.toText().orEmpty()
        if (prompt.startsWith(me.rerere.rikkahub.room.RoomRouter.PROMPT_HEAD)) {
            routerPrompts += prompt
            val answer = synchronized(routes) { routes.removeFirstOrNull() } ?: NOBODY_IN_PARTICULAR
            return TextGenerationResult(
                id = "${params.model.modelId}-route-${routerPrompts.size}",
                model = params.model.modelId,
                message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(answer))),
                finishReason = "stop",
                usage = routeUsage,
            )
        }
        val (step, replyNo) = next(params.model.modelId, messages, streamed = false, params.reasoningLevel, params.tools.map { it.name }, params.model.tools, params.customHeaders)
        val reply = when (step) {
            is Step.Fail -> throw step.error
            is Step.Reply -> step.message.also { if (step.pauseAfterChunk != null) pause(params.model.modelId, replyNo) }
        }
        val callsTool = reply.parts.any { it is UIMessagePart.Tool }
        return TextGenerationResult(
            id = "${params.model.modelId}-reply-$replyNo",
            model = params.model.modelId,
            message = reply,
            finishReason = reply.finishReason ?: if (callsTool) "tool_calls" else "stop",
        )
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> {
        val modelId = params.model.modelId
        maxRequestChars?.let { limit ->
            if (requestChars(messages) > limit) {
                refusedTooLong.incrementAndGet()
                throw IllegalStateException("This model's maximum context length is $limit characters")
            }
        }
        val (step, replyNo) = next(modelId, messages, streamed = true, params.reasoningLevel, params.tools.map { it.name }, params.model.tools, params.customHeaders)
        val reply = when (step) {
            is Step.Fail -> throw step.error
            is Step.Reply -> step
        }
        val chunks = scriptedChunks(reply.message, "$modelId-reply-$replyNo")
        val reads = java.util.concurrent.atomic.AtomicInteger()
        return flow {
            val breakNow = reply.breakFirstRead?.takeIf { reads.getAndIncrement() == 0 }
            chunks.forEachIndexed { index, chunk ->
                emit(chunk)
                if (breakNow != null) {
                    kotlinx.coroutines.delay(FAIL_SETTLE_MS)
                    throw breakNow
                }
                if (reply.pauseAfterChunk == index) pause(modelId, replyNo)
                if (reply.failAfterChunk == index) {
                    // Let what arrived reach the loop first (it batches what arrives together), so
                    // this is a failure after real output, which is never retried.
                    kotlinx.coroutines.delay(FAIL_SETTLE_MS)
                    throw reply.failure ?: IllegalStateException("scripted failure mid-reply")
                }
            }
        }
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> = error("not used")

    companion object {
        private const val FAIL_SETTLE_MS = 100L

        /** The router's answer when a scenario scripts none: the message is for the group in general. */
        const val NOBODY_IN_PARTICULAR = """{"to": [], "everyone": false, "greeting": false}"""

        fun reply(text: String, pauseAfterChunk: Int? = null, usage: TokenUsage? = null) = Step.Reply(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)), usage = usage),
            pauseAfterChunk,
        )

        fun toolCall(id: String, name: String, input: String, usage: TokenUsage? = null) = Step.Reply(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Tool(toolCallId = id, toolName = name, input = input)),
                usage = usage,
            ),
        )

        fun fail(message: String) = Step.Fail(IllegalStateException(message))

        /** Thinking, then [text]: chunks 0-2 are the thinking, 3-6 the text. */
        fun think(thought: String, text: String, pauseAfterChunk: Int? = null) = Step.Reply(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Reasoning(reasoning = thought, finishedAt = null), UIMessagePart.Text(text)),
            ),
            pauseAfterChunk,
        )

        /** [text] whose stream breaks after its first half (chunk 1). */
        fun failMidway(text: String) = Step.Reply(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text))),
            failAfterChunk = 1,
        )

        /** [text] whose stream breaks with [failure] after its first half (chunk 1). */
        fun dropMidway(text: String, failure: Throwable = java.io.IOException("connection reset")) = Step.Reply(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text))),
            failAfterChunk = 1,
            failure = failure,
        )
    }
}

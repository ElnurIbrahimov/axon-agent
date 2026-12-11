package me.rerere.llamacpp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.json.JSONArray
import org.json.JSONObject
import kotlin.uuid.ExperimentalUuidApi

/**
 * Converts the app's messages and tools into the OpenAI-shaped request that
 * llama.cpp's chat template layer consumes. The shape is deliberately the same one the
 * app already builds for Chat Completions, so there is one wire format to reason about.
 */
object ChatRequestMapper {

    /**
     * [temperature], [topP], [topK] and [repeatPenalty] are the sampling settings: the
     * assistant's own, or the model's defaults for what it left unset ([SamplerDefaults]). The
     * native side copies them into the applied-template blob and hands them to the sampler; a
     * null or non-finite value leaves its key out, so the sampler keeps llama.cpp's defaults
     * (0.8, 0.95, 40 and no repeat penalty). A temperature of 0 samples greedily, which makes
     * replies repeatable; a top-k of 0 turns top-k off.
     *
     * [reasoningLevel] becomes the template's thinking settings: "enable_thinking" always (the
     * template's own default is to think, so off has to be said), and for a level that thinks a
     * "reasoning_effort" template variable and a "reasoning_budget_tokens" cap on the thinking,
     * sized to leave room for the answer in a reply of [replyTokens] (see [thinkingBudget]).
     * Null sends none of them, for a model whose template cannot think.
     *
     * [sharedStart] asks native code where the prompt stops being the same for every chat of the
     * assistant ("shared_start_tokens", [PromptStarts]): a chat's request asks, a helper's or a
     * speed test's does not, and pays nothing for it.
     */
    fun toRequestJson(
        messages: List<UIMessage>,
        tools: List<Tool>,
        temperature: Float? = null,
        topP: Float? = null,
        reasoningLevel: ReasoningLevel? = null,
        replyTokens: Int? = null,
        topK: Int? = null,
        repeatPenalty: Float? = null,
        sharedStart: Boolean = false,
    ): String {
        val root = JSONObject()
        root.put("messages", messagesArray(messages))
        if (sharedStart) {
            root.put("shared_start", true)
        }
        // Absent rather than empty: an empty array makes some templates emit a tool
        // preamble describing no tools at all.
        if (tools.isNotEmpty()) {
            root.put("tools", toolsArray(tools))
        }
        // JSON has no NaN or infinity, so such a value could not be written at all.
        if (temperature != null && temperature.isFinite()) {
            root.put("temperature", temperature.toDouble())
        }
        if (topP != null && topP.isFinite()) {
            root.put("top_p", topP.toDouble())
        }
        if (topK != null) {
            root.put("top_k", topK)
        }
        // llama.cpp refuses a penalty that is not above 0.
        if (repeatPenalty != null && repeatPenalty.isFinite() && repeatPenalty > 0f) {
            root.put("repeat_penalty", repeatPenalty.toDouble())
        }
        if (reasoningLevel != null) {
            val thinking = thinksAt(reasoningLevel)
            root.put("enable_thinking", thinking)
            if (thinking) {
                root.put("chat_template_kwargs", JSONObject().put("reasoning_effort", reasoningEffort(reasoningLevel)))
                root.put("reasoning_budget_tokens", thinkingBudget(reasoningLevel, replyTokens))
            }
        }
        return root.toString()
    }

    /** What a reply keeps for its answer after the thinking (see [thinkingBudget]). */
    private const val ANSWER_RESERVE_TOKENS = 512

    /**
     * The thinking budget for [level] in a reply capped at [replyTokens]: the level's own budget,
     * but never so much that the answer has no room. The reply keeps [ANSWER_RESERVE_TOKENS] for
     * it, or half the reply when the cap is small. Without that, a HIGH budget (8000) outran the
     * default 2048-token reply: the model thought until the cap and never answered.
     */
    internal fun thinkingBudget(level: ReasoningLevel, replyTokens: Int?): Int {
        if (replyTokens == null) return level.budgetTokens
        val room = maxOf(replyTokens - ANSWER_RESERVE_TOKENS, replyTokens / 2)
        return minOf(level.budgetTokens, room).coerceAtLeast(1)
    }

    /**
     * Whether a local model thinks at [level]. AUTO means no thinking here: left to the
     * template, every thinking model would think on every reply, which on a phone costs minutes.
     */
    internal fun thinksAt(level: ReasoningLevel): Boolean = level.isEnabled && level != ReasoningLevel.AUTO

    /** The two-step effort scale templates such as Spark-X2.6's read: low or high. */
    internal fun reasoningEffort(level: ReasoningLevel): String = when (level) {
        ReasoningLevel.HIGH, ReasoningLevel.XHIGH, ReasoningLevel.MAX -> "high"
        else -> "low"
    }

    /**
     * Drops the oldest turns until the conversation's history (every message but the system
     * ones) fits [budgetBytes].
     *
     * The newest non-system turn is always kept, even if it alone exceeds the budget:
     * sending a conversation with no user turn breaks the chat template, and an
     * overflowing prompt that produces a readable error beats that. System messages are
     * kept too, since the template needs them, and are not measured: [budgetBytes] is what
     * is left once the planner reserved their bytes (ContextPlan.reservedInputBytes).
     * Measured here as well, a long system prompt counted twice and left room for nothing
     * but the newest message.
     */
    fun trimToBudget(messages: List<UIMessage>, budgetBytes: Int): List<UIMessage> {
        if (messages.isEmpty()) return messages

        fun sizeOf(list: List<UIMessage>): Int = historyBytes(list)

        val total = sizeOf(messages)
        if (total <= budgetBytes) return messages

        // F6 - the cut moves in steps of a good share of the budget, not one turn at a time. The
        // runtime reuses the longest cached token prefix, and dropping one more old turn on every
        // request moved the start each time, so every turn re-read the whole prompt (the JNI notes
        // put a 6.6K-token prefill near ten minutes on the phone). Rounding the bytes to drop up
        // to a whole step gives the same cut for many turns in a row; the oldest turns never
        // change, so the same target lands on the same message.
        val step = (budgetBytes * CUT_STEP_FRACTION).toLong().coerceAtLeast(1L)
        val excess = (total - budgetBytes).toLong()
        val target = (excess + step - 1) / step * step

        var working = messages
        var dropped = 0L
        // Stop once only one non-system turn remains: that survivor is always the
        // newest one, since each iteration only ever removes the oldest, and it must
        // never be dropped even if it alone pushes the request over budget.
        var droppableCount = working.count { it.role != MessageRole.SYSTEM }
        while (droppableCount > 1 && dropped < target) {
            val index = working.indexOfFirst { it.role != MessageRole.SYSTEM }
            if (index < 0) break
            dropped += sizeOf(listOf(working[index]))
            working = working.toMutableList().apply { removeAt(index) }
            droppableCount--
        }
        // Per-message sizes only approximate the joined array: finish the job turn by turn.
        while (droppableCount > 1 && sizeOf(working) > budgetBytes) {
            val index = working.indexOfFirst { it.role != MessageRole.SYSTEM }
            if (index < 0) break
            working = working.toMutableList().apply { removeAt(index) }
            droppableCount--
        }
        return working
    }

    /** Share of the budget one trimming step frees (the cut holds still while a step lasts). */
    internal const val CUT_STEP_FRACTION = 0.4

    /**
     * [trimToBudget] in whole turns: its cut, moved on to the start of the next turn. A turn is a
     * user message the owner wrote and everything after it up to the next one: the replies, a
     * tool call and its result, and what the app put in on the way (a continue request, a
     * steering note, a room cue: user messages marked UIMessage.isSynthetic). So a tool call never
     * loses its result, and the history opens with the owner's words, never with a request of the
     * app's that points at messages no longer sent. A cut inside the newest turn moves back to
     * that turn's start instead: the owner's newest message always stays. System messages always
     * stay.
     */
    internal fun trimTurnsToBudget(messages: List<UIMessage>, budgetBytes: Int): List<UIMessage> {
        val kept = trimToBudget(messages, budgetBytes)
        if (kept.size == messages.size) return kept
        // trimToBudget only ever drops the oldest messages, so where its history starts is the cut.
        val cut = startOf(messages, kept)
        val starts = turnStarts(messages)
        return keptFrom(messages, starts.firstOrNull { it >= cut } ?: starts.lastOrNull() ?: cut)
    }

    /** The system messages and the newest turn of [messages] (see [trimTurnsToBudget]): the
     *  least a request can carry. */
    internal fun newestTurn(messages: List<UIMessage>): List<UIMessage> =
        keptFrom(messages, turnStarts(messages).lastOrNull() ?: messages.indexOfLast { it.role != MessageRole.SYSTEM })

    /** Where the turn holding the message with [id] (see [firstMessageId]) starts in [messages]
     *  (the history's first message, for one before the first turn), or -1 when it is gone. */
    internal fun turnStartOf(messages: List<UIMessage>, id: String?): Int {
        val index = indexOfMessage(messages, id)
        if (index < 0) return -1
        return turnStarts(messages).lastOrNull { it <= index }
            ?: messages.indexOfFirst { it.role != MessageRole.SYSTEM }
    }

    /**
     * Where [messages]' turns start (see [trimTurnsToBudget]): at each user message the owner
     * wrote. A history with none of them, one the app opened itself, counts every user message.
     */
    private fun turnStarts(messages: List<UIMessage>): List<Int> {
        val owners = messages.indices.filter { messages[it].role == MessageRole.USER && !messages[it].isSynthetic }
        return owners.ifEmpty { messages.indices.filter { messages[it].role == MessageRole.USER } }
    }

    /** Where [kept], [messages] less some of their oldest history, starts in them: the index of
     *  its first message after the system ones (messages.size when it keeps none of them). */
    internal fun startOf(messages: List<UIMessage>, kept: List<UIMessage>): Int {
        val history = messages.indices.filter { messages[it].role != MessageRole.SYSTEM }
        return history.getOrElse(history.size - kept.count { it.role != MessageRole.SYSTEM }) { messages.size }
    }

    /** The system messages, and every other message from [start] on. */
    internal fun keptFrom(messages: List<UIMessage>, start: Int): List<UIMessage> =
        messages.filterIndexed { index, message -> message.role == MessageRole.SYSTEM || index >= start }

    /** Bytes of [messages]' history, its messages but the system ones, as they go into the
     *  request's "messages" array: the measure every trim uses. */
    internal fun historyBytes(messages: List<UIMessage>): Int =
        messagesArray(messages.filter { it.role != MessageRole.SYSTEM }).toString().toByteArray().size

    /**
     * The id of [messages]' first message after the system prompt that the app did not put in
     * (UIMessage.isSynthetic), or null when there is none: where the conversation, or a trimmed
     * request, starts. The filler the app puts before an assistant-first history is new on every
     * request, so it cannot tell where anything starts.
     */
    @OptIn(ExperimentalUuidApi::class)
    internal fun firstMessageId(messages: List<UIMessage>): String? =
        messages.firstOrNull { it.role != MessageRole.SYSTEM && !it.isSynthetic }?.id?.toString()

    /** Where in [messages] the message with [id] (see [firstMessageId]) is, or -1. */
    @OptIn(ExperimentalUuidApi::class)
    internal fun indexOfMessage(messages: List<UIMessage>, id: String?): Int =
        if (id == null) -1 else messages.indexOfFirst { it.id.toString() == id }

    /** The metadata key that marks a system message's text part as one that leads the first user
     *  message instead ([leadsFirstUserMessage]). */
    const val LEADS_FIRST_USER_MESSAGE = "llamacpp_leads_first_user_message"

    /**
     * [text] as a part of the system message that the request carries at the head of its first user
     * message instead, as "<context>…</context>" and a blank line, before any context that message
     * carries itself: a chat's own context (its memories, today's date). The templates put the tools
     * after the system text, or before it (Spark-X2.6), so only what comes after the system text and
     * the tools can differ from chat to chat and still leave everything before it shared by every
     * chat of the assistant: the start a chat loads instead of reading it ([PromptStarts]). It moves
     * with the history the request keeps: the first user message the trim left gets it. [text] is
     * the text as it would end the system message, "\n\n<context>…</context>", and stays there when
     * the request has no user message, when the system message holds nothing else, and for every
     * other provider (a failover's).
     */
    fun leadsFirstUserMessage(text: String): UIMessagePart.Text =
        UIMessagePart.Text(text, buildJsonObject { put(LEADS_FIRST_USER_MESSAGE, true) })

    /** Whether [part] is one [leadsFirstUserMessage] made. */
    private fun leadsFirstUser(part: UIMessagePart.Text): Boolean =
        (part.metadata?.get(LEADS_FIRST_USER_MESSAGE) as? JsonPrimitive)?.booleanOrNull == true

    fun toolDeclarations(tools: List<Tool>): List<ToolDeclaration> {
        val array = toolsArray(tools)
        return tools.mapIndexed { index, tool ->
            ToolDeclaration(
                name = tool.name,
                jsonBytes = array.getJSONObject(index).toString().toByteArray().size,
            )
        }
    }

    /** Whether [message] is a system message with text of its own besides the parts that would lead
     *  the first user message. One holding nothing else keeps them: with no system message a
     *  template may write a persona of its own instead (Nanbeige's does). */
    private fun hasOwnSystemText(message: UIMessage): Boolean =
        message.role == MessageRole.SYSTEM &&
            message.parts.any { it is UIMessagePart.Text && !leadsFirstUser(it) && it.text.isNotBlank() }

    private fun messagesArray(messages: List<UIMessage>): JSONArray {
        // The system parts that lead the first user message instead, when there is one.
        val firstUser = messages.indexOfFirst { it.role == MessageRole.USER }
        val leading = if (firstUser < 0) {
            emptyList()
        } else {
            messages.filter(::hasOwnSystemText)
                .flatMap { it.parts.filterIsInstance<UIMessagePart.Text>().filter(::leadsFirstUser) }
        }
        val array = JSONArray()
        messages.forEachIndexed { index, message ->
            when {
                message.role == MessageRole.ASSISTANT -> addAssistantMessages(array, message)
                leading.isNotEmpty() && hasOwnSystemText(message) -> addPlainMessage(
                    array,
                    message,
                    message.parts.filterIsInstance<UIMessagePart.Text>().filterNot(::leadsFirstUser),
                )
                index == firstUser && leading.isNotEmpty() -> addPlainMessage(
                    array,
                    message,
                    leading.map { UIMessagePart.Text(it.text.trim('\n') + "\n\n") } +
                        message.parts.filterIsInstance<UIMessagePart.Text>(),
                )
                else -> addPlainMessage(array, message)
            }
        }
        return array
    }

    private fun addPlainMessage(
        array: JSONArray,
        message: UIMessage,
        parts: List<UIMessagePart.Text> = message.parts.filterIsInstance<UIMessagePart.Text>(),
    ) {
        val role = when (message.role) {
            MessageRole.USER -> "user"
            MessageRole.SYSTEM -> "system"
            MessageRole.TOOL -> "tool"
            MessageRole.ASSISTANT -> "assistant" // handled by addAssistantMessages
        }
        val text = parts.joinToString("") { it.text }
        array.put(JSONObject().put("role", role).put("content", text))
    }

    /**
     * Splits an assistant message on tool boundaries using the same grouping the app's
     * own Chat Completions provider uses, so a turn that talks, calls a tool, then talks
     * again becomes three messages (assistant, tool, assistant) with the tool result
     * sitting between the two assistant turns, instead of one message that glues both
     * texts together and announces the call before the result exists. Also guarantees
     * every entry in a group's tool_calls has a matching tool message, because
     * [groupPartsByToolBoundary] only ever groups executed tools into [PartGroup.Tools];
     * an unexecuted (pending-approval) tool part lands in [PartGroup.Content] instead and
     * is silently dropped, exactly like the reference does.
     */
    private fun addAssistantMessages(array: JSONArray, message: UIMessage) {
        val groups = groupPartsByToolBoundary(message.parts)
        val contentBuffer = mutableListOf<UIMessagePart>()

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    contentBuffer += group.parts
                }

                is PartGroup.Tools -> {
                    assistantMessage(contentBuffer, group.tools)?.let { array.put(it) }
                    contentBuffer.clear()
                    for (tool in group.tools) {
                        array.put(toolResultMessage(tool))
                    }
                }
            }
        }

        // Trailing text after the last tool call, or the whole message when it never
        // called a tool at all.
        assistantMessage(contentBuffer, emptyList())?.let { array.put(it) }
    }

    /** Null when there is nothing to say and nothing was called, matching the reference. */
    private fun assistantMessage(contentParts: List<UIMessagePart>, tools: List<UIMessagePart.Tool>): JSONObject? {
        val text = contentParts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        if (text.isBlank() && tools.isEmpty()) return null

        val obj = JSONObject().put("role", "assistant").put("content", text)
        if (tools.isNotEmpty()) {
            val calls = JSONArray()
            for (part in tools) {
                calls.put(
                    JSONObject()
                        .put("id", part.toolCallId)
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", part.toolName)
                                // Normalized the same way ChatCompletionsAPI does, so a
                                // stream cut mid-argument never sends broken JSON.
                                .put("arguments", part.inputAsJson().toString()),
                        )
                )
            }
            obj.put("tool_calls", calls)
        }
        return obj
    }

    private fun toolResultMessage(tool: UIMessagePart.Tool): JSONObject {
        val output = tool.output
            .filterIsInstance<UIMessagePart.Text>()
            .joinToString("") { it.text }
        return JSONObject()
            .put("role", "tool")
            .put("name", tool.toolName)
            .put("tool_call_id", tool.toolCallId)
            .put("content", output)
    }

    private fun toolsArray(tools: List<Tool>): JSONArray {
        val array = JSONArray()
        for (tool in tools) {
            // parameters is a lambda returning InputSchema?, and InputSchema is
            // @Serializable, so encode it with kotlinx and re-read it as org.json to
            // keep one JSON object model in this file.
            val schema = tool.parameters()
            val schemaJson = if (schema == null) {
                JSONObject().put("type", "object").put("properties", JSONObject())
            } else {
                JSONObject(Json.encodeToString(InputSchema.serializer(), schema))
            }
            array.put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", tool.name)
                            .put("description", tool.description)
                            .put("parameters", schemaJson)
                    )
            )
        }
        return array
    }
}

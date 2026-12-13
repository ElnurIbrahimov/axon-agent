package me.rerere.ai.provider.providers.openai

import android.util.Log
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.stream.DecodeResult
import me.rerere.ai.provider.stream.ProviderInterruptedException
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.provider.stream.StreamChunkDecoder
import me.rerere.ai.ui.PROVIDER_INTERRUPTED_FINISH_REASONS
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.OpenRouterReasoningMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.json
import me.rerere.ai.util.parseErrorDetail
import me.rerere.common.http.jsonArrayOrNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonPrimitiveOrNull
import kotlin.time.Clock

private const val TAG = "ChatCompletionsDecoder"

/**
 * Token usage of a chat-completions response or stream chunk (`usage`). Hosts report the cache
 * hit in different places, so each known shape is tried in turn.
 */
internal fun parseChatCompletionsUsage(usage: JsonObject?): TokenUsage? {
    if (usage == null) return null
    return TokenUsage(
        promptTokens = usage["prompt_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
        completionTokens = usage["completion_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
        totalTokens = usage["total_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
        // 各 provider 汇报缓存命中的字段形状不统一，按方言兜底解析（#1576）：
        // OpenAI 嵌套 -> Moonshot 顶层 cached_tokens -> DeepSeek prompt_cache_hit_tokens
        cachedTokens = usage["prompt_tokens_details"]?.jsonObjectOrNull
            ?.get("cached_tokens")?.jsonPrimitive?.intOrNull
            ?: usage["cached_tokens"]?.jsonPrimitive?.intOrNull
            ?: usage["prompt_cache_hit_tokens"]?.jsonPrimitive?.intOrNull
            ?: 0,
        reasoningTokens = usage["completion_tokens_details"]?.jsonObjectOrNull
            ?.get("reasoning_tokens")?.jsonPrimitive?.intOrNull ?: 0,
        // OpenRouter reports the generation cost (USD) in the usage object when the
        // request asks for it via usage:{include:true}, the streamed usage chunk included.
        // Other OpenAI-compatible providers omit it, which leaves the cost null.
        cost = usage["cost"]?.jsonPrimitive?.doubleOrNull,
    )
}

internal class ChatCompletionsStreamDecoder : StreamChunkDecoder {
    private val streamState = ChatCompletionsStreamState(
        hasReasoningDetails = { pendingDetailIndexes.isNotEmpty() },
        reasoningDetails = { afterToolCalls -> takeReasoningMetadata(afterToolCalls) },
    )
    private val toolIdsByIndex = mutableMapOf<Int, String>()
    /** The function name seen for each call slot (parallel-merge guard). */
    private val toolNamesByIndex = mutableMapOf<Int, String>()
    /**
     * OpenRouter `reasoning_details`, per index. The streamed text fields grow in builders and the
     * metadata object is built once, when the reasoning part closes: rebuilding the whole array
     * (and re-concatenating every signature and text) on each chunk was quadratic in the length
     * of the thinking.
     */
    private class ReasoningDetailAcc {
        val fields = LinkedHashMap<String, JsonElement>()
        val deltas = LinkedHashMap<String, StringBuilder>()
    }
    private val reasoningDetailsByIndex = java.util.TreeMap<Int, ReasoningDetailAcc>()

    /**
     * The detail indexes the next closing reasoning part carries: those touched since the last
     * part closed. Each part carries its own details only; carrying every detail seen so far sent
     * the earlier ones again with each later part. A late field for a detail an earlier part
     * already carried goes with the next part, so it is not lost.
     */
    private val pendingDetailIndexes = java.util.TreeSet<Int>()
    private var responseId: String? = null

    /**
     * Prefix for the ids made up for hosts that send no tool-call id. It used to be the response
     * id, which some hosts send blank or constant, so step 2's first call got step 1's id: the
     * handler took it for the already-executed call, the new call never ran and the turn ended
     * silently. One random prefix per decoder (one request) keeps every step's ids apart, the
     * same fix GeminiToolCallIds made; no ':' either, which Claude's id pattern rejects.
     */
    private val syntheticIdScope = java.util.UUID.randomUUID().toString().take(8)
    private var responseModel: String? = null
    private var finishReason: String? = null
    private var lastOpenedToolIndex: Int? = null

    /** Slots whose id the provider sent (not a synthetic one). */
    private val realIdSlots = mutableSetOf<Int>()

    /** Provider index -> the slot its id-less continuations go to, once the index was reused. */
    private val slotByProviderIndex = mutableMapOf<Int, Int>()

    /** Slots for calls that reuse a provider index; far above any index a provider sends. */
    private var nextExtraSlot = 1_000_000
    private var finished = false

    /** [StreamChunkDecoder.sawTerminalMarker] bookkeeping. */
    private var doneSeen = false

    /** DeepSeek's tool-call markup leaking into the text channels; see DsmlToolCalls.kt. */
    private val contentDsml = DsmlStreamFilter()
    private val reasoningDsml = DsmlStreamFilter()

    /** Calls written inside the reasoning: they run at the end, and only when nothing else did. */
    private val reasoningDsmlCalls = mutableListOf<DsmlToolCall>()
    private var dsmlCallCount = 0
    private var ranDsmlCall = false
    private var sawNativeToolCall = false
    private var sawAnswerText = false

    override fun accept(event: SseEvent): DecodeResult {
        if (finished) return DecodeResult(completed = true)
        // Trim first: some dialects send "[DONE] " (or pad it).
        if (event.data.trim() == "[DONE]") {
            doneSeen = true
            return DecodeResult(finish(), completed = true)
        }

        val chunks = buildList {
            payloadsOf(event.data).forEach { payload ->
                // "error": null is a keep-alive on some dialect
                // streams; only a real error element throws.
                payload["error"]
                    ?.takeIf { it !is kotlinx.serialization.json.JsonNull }
                    ?.let { throw it.parseErrorDetail() }
                responseId = payload["id"]?.jsonPrimitive?.contentOrNull ?: responseId
                responseModel = payload["model"]?.jsonPrimitive?.contentOrNull ?: responseModel

                payload["choices"]?.jsonArrayOrNull?.firstOrNull()?.jsonObjectOrNull?.let { choice ->
                    (choice["delta"]?.jsonObjectOrNull ?: choice["message"]?.jsonObjectOrNull)?.let { message ->
                        val messageWithoutTools = JsonObject(message.filterKeys { it != "tool_calls" })
                        addAll(streamState.append(recoverDsml(parseMessage(messageWithoutTools)), responseId))

                        message["tool_calls"]?.jsonArrayOrNull?.forEachIndexed { fallbackIndex, element ->
                            val toolCall = element.jsonObjectOrNull ?: return@forEachIndexed
                            sawNativeToolCall = true
                            val realId = toolCall["id"]?.jsonPrimitive?.contentOrNull
                                ?.takeIf { it.isNotBlank() }
                            val incomingName = toolCall["function"]?.jsonObjectOrNull
                                ?.get("name")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                            val providerIndex = toolCall["index"]?.jsonPrimitive?.intOrNull
                            val index = if (providerIndex != null) {
                                val slot = slotByProviderIndex[providerIndex] ?: providerIndex
                                val openId = toolIdsByIndex[slot]
                                if (realId != null && openId != null && openId != realId && slot in realIdSlots) {
                                    // A different real id on an index that already has one: some
                                    // providers send every parallel call at index 0 and tell them
                                    // apart only by id. Open a new slot (or return to the call
                                    // that id opened); id-less continuations follow it.
                                    (toolIdsByIndex.entries.firstOrNull { it.value == realId }?.key ?: nextExtraSlot++)
                                        .also { slotByProviderIndex[providerIndex] = it }
                                } else {
                                    slot
                                }
                            } else run {
                                // Full-protocol round - index-less dialects: a chunk carrying
                                // a NEW non-blank id opens the next tool slot (previously every
                                // chunk reused fallback slot 0, so a second parallel call never
                                // existed and its arguments concatenated onto the first). Id-less
                                // chunks continue the most recently opened call.
                                val knownIndex = realId?.let { rid ->
                                    toolIdsByIndex.entries.firstOrNull { it.value == rid }?.key
                                }
                                when {
                                    knownIndex != null -> knownIndex
                                    realId != null -> (toolIdsByIndex.keys.maxOrNull() ?: -1) + 1
                                    // A dialect that omits BOTH id and
                                    // index still names the function. When that name differs from
                                    // the open call's, this is a second parallel call: open a new
                                    // slot instead of concatenating two calls' arguments into one.
                                    incomingName != null &&
                                        lastOpenedToolIndex != null &&
                                        toolNamesByIndex[lastOpenedToolIndex!!]?.let { it != incomingName } == true ->
                                        (toolIdsByIndex.keys.maxOrNull() ?: -1) + 1
                                    else -> lastOpenedToolIndex ?: fallbackIndex
                                }
                            }
                            if (incomingName != null) toolNamesByIndex[index] = incomingName
                            // Track the open call unconditionally: a dialect
                            // that identifies its calls only by NAME must still leave a pointer the
                            // next chunk can compare against, otherwise the second parallel call
                            // merges into the first. (For an id-less continuation this is a no-op:
                            // the resolved index IS the open one.)
                            lastOpenedToolIndex = index
                            // First id wins for an index, and a blank id is
                            // absent: if an earlier delta already opened this tool (possibly
                            // under a synthetic id), a late real id must NOT re-key it - the
                            // later append would open a second tool part and leave the first
                            // empty. Streams that never send ids keep the synthetic id.
                            val toolId = toolCall["id"]?.jsonPrimitive?.contentOrNull
                                ?.takeIf { it.isNotBlank() }
                                ?.let { real -> toolIdsByIndex.getOrPut(index) { real } }
                                ?: toolIdsByIndex.getOrPut(index) {
                                    "call_${syntheticIdScope}_$index"
                                }
                            if (realId != null && toolId == realId) realIdSlots += index
                            val function = toolCall["function"]?.jsonObjectOrNull
                            addAll(streamState.append(
                                UIMessage(
                                    role = MessageRole.ASSISTANT,
                                    parts = listOf(UIMessagePart.Tool(
                                        toolCallId = toolId,
                                        toolName = function?.get("name")?.jsonPrimitive?.contentOrNull ?: "",
                                        input = function?.get("arguments")?.jsonPrimitive?.contentOrNull ?: "",
                                        output = emptyList(),
                                    )),
                                ),
                                responseId,
                            ))
                        }
                    }
                    choice["finish_reason"]?.jsonPrimitive?.contentOrNull?.let { finishReason = it }
                }
                parseChatCompletionsUsage(payload["usage"] as? JsonObject)?.let { add(StreamChunk.Usage(it)) }
            }
        }
        // A role-only or empty delta is the host saying "working"; the stall watchdog needs a
        // chunk to see it (SSE comment keep-alives never reach the decoder at all).
        return DecodeResult(chunks.ifEmpty { listOf(StreamChunk.Heartbeat) })
    }

    /**
     * The JSON objects an event carries. SSE joins a multi-line `data:` payload with "\n", so a
     * proxy that pretty-prints its chunks sends one object over several lines: the whole payload
     * is parsed first. Only when it is not one object is it read line by line, and a line that
     * fails is skipped (one malformed line used to abort the whole event's deltas).
     */
    private fun payloadsOf(data: String): List<JsonObject> {
        val whole = data.trim()
        (runCatching { json.parseToJsonElement(whole) }.getOrNull() as? JsonObject)?.let { return listOf(it) }
        return whole.split("\n").filter(String::isNotBlank).mapNotNull { line ->
            runCatching { json.parseToJsonElement(line).jsonObject }.getOrElse {
                Log.w(TAG, "skipping malformed SSE line: ${it.message}")
                null
            }
        }
    }

    override fun onClosed(): List<StreamChunk> = finish()

    /** finish_reason or [DONE] closes the stream legitimately. */
    override val sawTerminalMarker: Boolean
        get() = finishReason != null || doneSeen

    /** A real finish reason arrived and the stream is not finished yet: the finish grace may run. */
    val sawFinishReason: Boolean
        get() = !finishReason.isNullOrBlank() && !finished

    private fun finish(): List<StreamChunk> {
        if (finished) return emptyList()
        finished = true
        // What the DSML filters still hold goes out before the parts close.
        val released = streamState.append(
            UIMessage(role = MessageRole.ASSISTANT, parts = flushDsml()),
            responseId,
        )
        // DeepSeek stopped the reply on its side: fail the attempt instead of finishing it.
        finishReason?.takeIf { it in PROVIDER_INTERRUPTED_FINISH_REASONS }?.let { reason ->
            throw ProviderInterruptedException(reason)
        }
        // `[DONE]` and a clean close are transport markers, not proof the
        // model finished. If a tool call's arguments never became valid JSON and no finish reason
        // arrived, fail the attempt so the retry policy re-requests instead of executing a
        // half-parsed call (the previous behaviour finalized it with whatever was buffered).
        streamState.unparsedToolCallWithoutFinishReason(finishReason != null)?.let { toolId ->
            throw java.io.IOException(
                "stream ended with an incomplete tool call ($toolId); refusing to execute it",
            )
        }
        // A recovered DSML call ends the turn the way a native one does.
        val reason = if (ranDsmlCall && finishReason == "stop") "tool_calls" else finishReason
        return released + streamState.finish(reason, responseId, responseModel)
    }

    /**
     * Takes DSML tool-call markup out of the text and reasoning of [message]: what may be shown
     * stays, finished blocks become tool parts in place (reasoning ones wait for [flushDsml]).
     */
    private fun recoverDsml(message: UIMessage): UIMessage {
        if (message.parts.none { it is UIMessagePart.Text || it is UIMessagePart.Reasoning }) return message
        return message.copy(
            parts = buildList<UIMessagePart> {
                message.parts.forEach { part ->
                    when (part) {
                        is UIMessagePart.Reasoning -> {
                            val pieces = reasoningDsml.feed(part.reasoning)
                            reasoningDsmlCalls += pieces.dsmlCalls()
                            add(part.copy(reasoning = pieces.dsmlText()))
                        }
                        is UIMessagePart.Text -> {
                            // The answer has started: release what the reasoning still holds.
                            if (reasoningDsml.holding) addReleasedReasoning(reasoningDsml.flush())
                            addAll(dsmlPieceParts(contentDsml.feed(part.text)))
                        }
                        else -> add(part)
                    }
                }
            },
        )
    }

    private fun flushDsml(): List<UIMessagePart> = buildList<UIMessagePart> {
        addReleasedReasoning(reasoningDsml.flush())
        addAll(dsmlPieceParts(contentDsml.flush()))
        if (reasoningDsmlCalls.isEmpty()) return@buildList
        if (shouldRunReasoningDsmlCalls(otherCalls = sawNativeToolCall || ranDsmlCall, answerText = sawAnswerText)) {
            reasoningDsmlCalls.forEach { add(dsmlToolPart(it)) }
            ranDsmlCall = true
        } else {
            Log.w(TAG, "not running ${reasoningDsmlCalls.size} DSML call(s) from the reasoning: the reply already answered")
        }
        reasoningDsmlCalls.clear()
    }

    private fun MutableList<UIMessagePart>.addReleasedReasoning(pieces: List<DsmlPiece>) {
        reasoningDsmlCalls += pieces.dsmlCalls()
        val text = pieces.dsmlText()
        if (text.isNotEmpty()) {
            add(UIMessagePart.Reasoning(reasoning = text, createdAt = Clock.System.now(), finishedAt = null, metadata = null))
        }
    }

    private fun dsmlPieceParts(pieces: List<DsmlPiece>): List<UIMessagePart> = pieces.mapNotNull { piece ->
        when (piece) {
            is DsmlPiece.Text -> piece.text.takeIf { it.isNotEmpty() }?.let { text ->
                if (text.isNotBlank()) sawAnswerText = true
                UIMessagePart.Text(text)
            }
            is DsmlPiece.Call -> {
                ranDsmlCall = true
                dsmlToolPart(piece.call)
            }
        }
    }

    private fun dsmlToolPart(call: DsmlToolCall) = UIMessagePart.Tool(
        toolCallId = dsmlCallId(syntheticIdScope, dsmlCallCount++),
        toolName = call.name,
        input = call.argumentsJson,
        output = emptyList(),
    )

    private fun parseMessage(payload: JsonObject): UIMessage {
        val role = MessageRole.valueOf(
            payload["role"]?.jsonPrimitive?.contentOrNull?.uppercase() ?: "ASSISTANT"
        )
        // Full-protocol round - OpenAI content-parts array form
        // ([{"type":"text","text":...}]) was silently dropped by the stream decoder even
        // though the non-stream parser handles it; join the text parts.
        val content = payload["content"]?.let { element ->
            when (element) {
                is JsonPrimitive -> element.contentOrNull ?: ""
                is JsonArray -> element.jsonArrayOrNull?.joinToString("") { part ->
                    part.jsonObjectOrNull?.get("text")?.jsonPrimitiveOrNull?.contentOrNull.orEmpty()
                } ?: ""
                else -> ""
            }
        } ?: ""
        val reasoning = payload["reasoning_content"]?.jsonPrimitiveOrNull?.contentOrNull
            ?: payload["reasoning"]?.jsonPrimitiveOrNull?.contentOrNull
            ?: payload["content"]?.takeIf { it is JsonArray }?.let { array ->
                array.jsonArrayOrNull?.getOrNull(0)?.jsonObjectOrNull
                    ?.get("thinking")?.jsonArrayOrNull?.getOrNull(0)?.jsonObjectOrNull
                    ?.get("text")?.jsonPrimitiveOrNull?.contentOrNull
            }
        val gotReasoningDetails = accumulateReasoningDetails(payload["reasoning_details"]?.jsonArrayOrNull)
        val images = payload["images"] as? JsonArray ?: JsonArray(emptyList())

        return UIMessage(
            role = role,
            parts = buildList {
                if (!reasoning.isNullOrEmpty() || gotReasoningDetails) {
                    add(UIMessagePart.Reasoning(
                        reasoning = reasoning.orEmpty(),
                        createdAt = Clock.System.now(),
                        finishedAt = null,
                        metadata = null,
                    ))
                }
                if (content.isNotEmpty()) add(UIMessagePart.Text(content))
                images.forEach { image ->
                    val imageObject = image.jsonObjectOrNull ?: return@forEach
                    if (imageObject["type"]?.jsonPrimitive?.contentOrNull != "image_url") return@forEach
                    val url = imageObject["image_url"]?.jsonObjectOrNull
                        ?.get("url")?.jsonPrimitive?.contentOrNull ?: return@forEach
                    // Mime-agnostic parse (png/jpeg/webp/...); see parseImageDataUri for why the
                    // old png-hardcoded substring was wrong for other mimes and non-data URLs.
                    val parsed = parseImageDataUri(url) ?: return@forEach
                    // Kept as a data URI: the "data:" header marks where a new image starts.
                    add(UIMessagePart.Image("data:${parsed.mime};base64,${parsed.base64}"))
                }
            },
            annotations = parseAnnotations(payload["annotations"]?.jsonArrayOrNull ?: JsonArray(emptyList())),
        )
    }

    /** True when [details] carried at least one entry. */
    private fun accumulateReasoningDetails(details: JsonArray?): Boolean {
        if (details == null) return false
        details.forEachIndexed { fallbackIndex, element ->
            val incoming = element.jsonObject
            val index = incoming["index"]?.jsonPrimitive?.intOrNull ?: fallbackIndex
            pendingDetailIndexes += index
            val acc = reasoningDetailsByIndex.getOrPut(index) { ReasoningDetailAcc() }
            incoming.forEach { (key, value) ->
                val delta = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (key in REASONING_DETAIL_DELTA_FIELDS && delta != null) {
                    acc.fields.remove(key)
                    acc.deltas.getOrPut(key) { StringBuilder() }.append(delta)
                } else {
                    acc.deltas.remove(key)
                    acc.fields[key] = value
                }
            }
        }
        return details.isNotEmpty()
    }

    /**
     * The closing reasoning part's metadata: its own details ([pendingDetailIndexes], taken) and,
     * when it began after [afterToolCalls] calls of this response, that count.
     */
    private fun takeReasoningMetadata(afterToolCalls: Int): JsonObject? {
        val entries = pendingDetailIndexes.mapNotNull { reasoningDetailsByIndex[it] }.map { acc ->
            buildJsonObject {
                acc.fields.forEach { (key, value) -> put(key, value) }
                acc.deltas.forEach { (key, text) -> put(key, JsonPrimitive(text.toString())) }
            }
        }
        pendingDetailIndexes.clear()
        if (entries.isEmpty() && afterToolCalls == 0) return null
        return OpenRouterReasoningMetadata(
            reasoningDetails = entries.takeIf { it.isNotEmpty() }?.let { JsonArray(it) },
            afterToolCalls = afterToolCalls.takeIf { it > 0 },
        ).toMetadata()
    }

    private fun parseAnnotations(array: JsonArray): List<UIMessageAnnotation> = array.mapNotNull { element ->
        val type = element.jsonObject["type"]?.jsonPrimitive?.contentOrNull
        when (type) {
            "url_citation" -> UIMessageAnnotation.UrlCitation(
                title = element.jsonObject["url_citation"]?.jsonObject
                    ?.get("title")?.jsonPrimitive?.contentOrNull ?: "",
                url = element.jsonObject["url_citation"]?.jsonObject
                    ?.get("url")?.jsonPrimitive?.contentOrNull ?: "",
            )
            else -> {
                // Newer providers add annotation types (file_citation,
                // web_search_result, ...). Skip unknown/missing types instead of throwing,
                // which used to abort the whole SSE event (all of its text/reasoning/tool
                // deltas) over one unrecognized citation.
                Log.w(TAG, "skipping unknown annotation type: $type")
                null
            }
        }
    }

    private class ChatCompletionsStreamState(
        private val hasReasoningDetails: () -> Boolean,
        /** The closing reasoning part's metadata, given how many of the response's calls came before it. */
        private val reasoningDetails: (afterToolCalls: Int) -> JsonObject?,
    ) {
        private var sequence = 0
        private var textId: String? = null
        private var reasoningId: String? = null
        /** How many tool calls of this response had started when the open reasoning part began. */
        private var reasoningAfterToolCalls = 0
        private var imageId: String? = null
        private val openToolIds = linkedSetOf<String>()
        private var lastToolId: String? = null
        /** Accumulated args per tool (replace-heuristic bookkeeping); a builder, so long args stay linear. */
        private val lastArgsByToolId = HashMap<String, StringBuilder>()
        /** Tools whose name has already been emitted (per-id name emit). */
        private val namedToolIds = HashSet<String>()

        // Parts follow arrival order: text or reasoning after a tool call is a new part after it.
        // They never close an open call, though: a call's arguments keep accumulating (and its
        // replace bookkeeping holds) when text or reasoning arrives between its chunks, as with
        // OpenRouter's Gemini 3, which sends a reasoning detail with each parallel call. Reasoning
        // that starts after calls of this response records how many (see afterToolCalls), so
        // replay can still send the batch as one assistant turn.
        fun append(message: UIMessage, sourceId: String?): List<StreamChunk> = buildList {
            message.parts.forEach { part ->
                when (part) {
                    is UIMessagePart.Text -> if (part.text.isNotEmpty()) {
                        addAll(closeReasoning()); addAll(closeImage())
                        val id = textId ?: nextId(sourceId, "text").also {
                            textId = it; add(StreamChunk.TextStart(it))
                        }
                        add(StreamChunk.TextDelta(id, part.text))
                    }
                    is UIMessagePart.Reasoning -> if (part.reasoning.isNotEmpty() || part.metadata != null || hasReasoningDetails()) {
                        addAll(closeText()); addAll(closeImage())
                        val id = reasoningId ?: nextId(sourceId, "reasoning").also {
                            reasoningId = it; reasoningAfterToolCalls = openToolIds.size
                            add(StreamChunk.ReasoningStart(it, part.metadata))
                        }
                        add(StreamChunk.ReasoningDelta(id, part.reasoning, part.metadata))
                    }
                    is UIMessagePart.Tool -> {
                        addAll(closeText()); addAll(closeReasoning()); addAll(closeImage())
                        val id = part.toolCallId.ifBlank { lastToolId ?: nextId(sourceId, "tool") }
                        var nameDelta = part.toolName
                        if (openToolIds.add(id)) {
                            nameDelta = ""
                            add(StreamChunk.ToolCallStart(id, part.toolName, part.metadata))
                            if (part.toolName.isNotEmpty()) namedToolIds.add(id)
                        } else if (nameDelta.isNotEmpty()) {
                            // Per-id name emit: a dialect that RESENDS
                            // the full name on every chunk used to duplicate it in the
                            // assembled call ("get_weatherget_weather"); only the first
                            // post-start name delta survives.
                            if (!namedToolIds.add(id)) nameDelta = ""
                        }
                        lastToolId = id
                        // Port the Google decoder's replace heuristic:
                        // a COMPLETE standalone JSON payload arriving after prior args
                        // REPLACES them (cumulative re-sends) instead of concatenating a
                        // second full object; fragmented payloads keep appending.
                        val previous = lastArgsByToolId.getOrPut(id) { StringBuilder() }
                        // Replace only when BOTH the accumulated
                        // value and the incoming payload are complete JSON objects (a true
                        // cumulative re-send). The old incoming-only test also fired on
                        // fragment dialects whose pieces happen to parse standalone
                        // ("{}", "{\"x\":1}"), silently dropping earlier fragments.
                        val replace = me.rerere.ai.util.shouldReplaceToolArgs(previous, part.input, json)
                        if (replace) previous.setLength(0)
                        previous.append(part.input)
                        if (nameDelta.isNotEmpty() || part.input.isNotEmpty()) {
                            add(StreamChunk.ToolCallDelta(id, nameDelta, part.input, part.metadata, replace = replace))
                        }
                    }
                    is UIMessagePart.Image -> {
                        addAll(closeText()); addAll(closeReasoning()); addAll(closeTools())
                        // A part with its own "data:" header is a whole new image; two images
                        // streamed one after another used to be glued into one broken image.
                        if (part.url.startsWith("data:")) addAll(closeImage())
                        val id = imageId ?: nextId(sourceId, "image").also {
                            imageId = it; add(StreamChunk.ImageStart(it, metadata = part.metadata))
                        }
                        add(StreamChunk.ImageDelta(id, part.url.substringAfter(";base64,", part.url), part.metadata))
                    }
                    else -> Unit
                }
            }
            if (message.annotations.isNotEmpty()) add(StreamChunk.Annotations(message.annotations))
        }

        fun finish(reason: String?, responseId: String?, model: String?): List<StreamChunk> = buildList {
            addAll(closeText()); addAll(closeReasoning()); addAll(closeImage()); addAll(closeTools())
            add(StreamChunk.Finish(reason, responseId, model))
        }

        /**
         * The id of a tool call whose streamed arguments never became valid
         * JSON, when the stream ended WITHOUT a finish reason. A `[DONE]` or a closed socket is a
         * transport marker, not evidence that the model finished the call: a gateway that cuts
         * upstream and closes cleanly would otherwise hand a half-parsed call to the executor.
         * Read BEFORE [finish] clears the accumulators.
         */
        fun unparsedToolCallWithoutFinishReason(hasFinishReason: Boolean): String? {
            if (hasFinishReason) return null
            return openToolIds.firstOrNull { id ->
                val args = lastArgsByToolId[id]?.toString().orEmpty()
                args.isNotBlank() && runCatching {
                    kotlinx.serialization.json.Json.parseToJsonElement(args)
                }.isFailure
            }
        }

        private fun closeText() = textId?.let { textId = null; listOf(StreamChunk.TextEnd(it)) }.orEmpty()
        private fun closeReasoning() = reasoningId?.let {
            reasoningId = null; listOf(StreamChunk.ReasoningEnd(it, reasoningDetails(reasoningAfterToolCalls)))
        }.orEmpty()
        private fun closeImage() = imageId?.let { imageId = null; listOf(StreamChunk.ImageEnd(it)) }.orEmpty()
        private fun closeTools() = openToolIds.toList().map { StreamChunk.ToolCallEnd(it) }.also {
            openToolIds.clear(); lastToolId = null
            lastArgsByToolId.clear(); namedToolIds.clear()
        }
        private fun nextId(sourceId: String?, kind: String): String =
            "${sourceId?.takeIf(String::isNotBlank)?.let { "$it:" }.orEmpty()}$kind-${++sequence}"
    }

    private companion object {
        val REASONING_DETAIL_DELTA_FIELDS = setOf("text", "summary", "data", "signature")
    }
}

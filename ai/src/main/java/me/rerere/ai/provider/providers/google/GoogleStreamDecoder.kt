package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.util.HttpException
import android.util.Log
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.stream.ContentBlockedException
import me.rerere.ai.provider.stream.DecodeResult
import me.rerere.ai.provider.stream.PromptBlockedException
import me.rerere.ai.provider.stream.ProviderInterruptedException
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.provider.stream.StreamChunkDecoder
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.json
import me.rerere.common.http.jsonPrimitiveOrNull
import kotlin.time.Clock

private const val TAG = "GoogleStreamDecoder"

/** Map a Google canonical status string onto an HTTP code for the retry policy. */
internal fun googleStatusToHttp(status: String): Int? = when (status) {
    "INVALID_ARGUMENT", "FAILED_PRECONDITION" -> 400
    "UNAUTHENTICATED" -> 401
    "PERMISSION_DENIED" -> 403
    "NOT_FOUND" -> 404
    "RESOURCE_EXHAUSTED" -> 429
    "INTERNAL" -> 500
    "UNAVAILABLE" -> 503
    "DEADLINE_EXCEEDED" -> 504
    else -> null
}

/**
 * Token usage of a generateContent response or stream event (`usageMetadata`). Thinking tokens
 * are billed as output, so they count toward the completion.
 */
internal fun parseGoogleUsage(usage: JsonObject?): TokenUsage? {
    if (usage == null) return null
    val promptTokens = usage["promptTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
    val thoughtTokens = usage["thoughtsTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
    val cachedTokens = usage["cachedContentTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
    val candidateTokens = usage["candidatesTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
    val totalTokens = usage["totalTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
    return TokenUsage(
        promptTokens = promptTokens,
        completionTokens = candidateTokens + thoughtTokens,
        totalTokens = totalTokens,
        cachedTokens = cachedTokens,
    )
}

/**
 * The step failed when Gemini ends with MALFORMED_FUNCTION_CALL (it wrote a call it could not
 * parse) or UNEXPECTED_TOOL_CALL (a call to a tool the request did not offer): the call it meant
 * to make is lost, so this is not an answer. A failed attempt says so honestly; with nothing
 * streamed yet the step is retried. Null for every other reason.
 */
internal fun googleFailedStep(finishReason: String?): ProviderInterruptedException? = when (finishReason) {
    "MALFORMED_FUNCTION_CALL" -> ProviderInterruptedException("the model wrote a tool call it could not finish (MALFORMED_FUNCTION_CALL)")
    "UNEXPECTED_TOOL_CALL" -> ProviderInterruptedException("the model called a tool this request does not offer (UNEXPECTED_TOOL_CALL)")
    else -> null
}

internal class GoogleStreamDecoder(
    private val responseId: String,
    private val model: String,
    // Ids for calls the response sends without one. One per decoder, i.e. per response.
    // Last so existing positional construction keeps working.
    private val toolIds: GeminiToolCallIds = GeminiToolCallIds(),
) : StreamChunkDecoder {
    private val streamState = GoogleStreamState()
    private var finishReason: String? = null
    private var finished = false

    /** [StreamChunkDecoder.sawTerminalMarker] bookkeeping. */
    private var doneSeen = false

    override fun accept(event: SseEvent): DecodeResult {
        if (finished) return DecodeResult(completed = true)
        // Trim before comparing: gateways pad the sentinel ("[DONE] ").
        if (event.data.trim() == "[DONE]") {
            doneSeen = true
            return DecodeResult(finish(), completed = true)
        }

        val jsonData = json.parseToJsonElement(event.data).jsonObject
        // Gemini can answer HTTP 200 with an error envelope instead of an
        // event stream (quota, invalid argument, backend unavailable). Without this the
        // decoder saw "no candidates", the stream closed without a terminal marker and the
        // turn failed with a generic StreamClosedBeforeTerminal while the real cause - and
        // its retry classification - was lost.
        jsonData["error"]?.let { errorElement ->
            val error = errorElement as? JsonObject ?: return@let
            val status = error["status"]?.jsonPrimitiveOrNull?.contentOrNull
            val message = error["message"]?.jsonPrimitiveOrNull?.contentOrNull
            val code = (error["code"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                ?: status?.let(::googleStatusToHttp)
            throw HttpException(
                message = message ?: status ?: "Gemini stream error",
                statusCode = code,
            )
        }
        val blockedReason = jsonData["promptFeedback"]?.jsonObject
            ?.get("blockReason")?.jsonPrimitiveOrNull?.contentOrNull
        if (blockedReason != null) {
            // A prompt block is deterministic for THIS provider: replaying the
            // same request just repeats the refusal. Typed so the retry loop skips it while
            // cross-provider failover stays available.
            throw PromptBlockedException(blockedReason)
        }

        val chunks = buildList {
            parseGoogleUsage(jsonData["usageMetadata"] as? JsonObject)?.let { add(StreamChunk.Usage(it)) }
            val candidate = jsonData["candidates"]?.jsonArray?.firstOrNull()?.jsonObject ?: return@buildList
            candidate["finishReason"]?.jsonPrimitive?.contentOrNull?.let { finishReason = it }
            // An output-side block (SAFETY/RECITATION/...) carries a block-type
            // finishReason; surface it as a typed failure instead of an empty "success".
            ContentBlockedException.fromFinishReason(finishReason)?.let { throw it }
            val content = candidate["content"]?.jsonObject ?: return@buildList
            val message = parseMessage(content, candidate["groundingMetadata"] as? JsonObject)
            addAll(streamState.append(message, responseId))
        }
        return DecodeResult(chunks)
    }

    override fun onClosed(): List<StreamChunk> = finish()

    /** A candidate finishReason (or [DONE]) closes the stream legitimately. */
    override val sawTerminalMarker: Boolean
        get() = finishReason != null || doneSeen

    private fun finish(): List<StreamChunk> {
        if (finished) return emptyList()
        finished = true
        googleFailedStep(finishReason)?.let { throw it }
        return streamState.finish(finishReason, responseId, model)
    }

    private fun parseMessage(content: JsonObject, groundingMetadata: JsonObject?): UIMessage = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = content["parts"]?.jsonArray?.mapIndexedNotNull { index, part ->
            parsePart(part.jsonObject, index)
        }.orEmpty(),
        annotations = parseAnnotations(groundingMetadata),
    )

    private fun parsePart(part: JsonObject, index: Int): UIMessagePart? = when {
        part.containsKey("text") -> {
            val text = part["text"]?.jsonPrimitive?.contentOrNull ?: ""
            val metadata = part.toGoogleThoughtMetadata()
            if (part["thought"]?.jsonPrimitive?.booleanOrNull == true) {
                UIMessagePart.Reasoning(text, Clock.System.now(), null, metadata)
            } else {
                UIMessagePart.Text(text, metadata)
            }
        }
        part.containsKey("functionCall") -> {
            val functionCall = part["functionCall"]!!.jsonObject
            // A response may omit the call id. The part index cannot stand in for it: Gemini
            // sends one functionCall per event, so every call is parts[0]. See
            // [GeminiToolCallIds] for the rules.
            val argsJson = functionCall["args"]?.let { json.encodeToString(it) } ?: "{}"
            val toolName = functionCall["name"]?.jsonPrimitive?.contentOrNull ?: ""
            val toolCallId = functionCall["id"]?.jsonPrimitive?.contentOrNull
                ?: toolIds.idFor(toolName, argsJson)
            UIMessagePart.Tool(
                toolCallId = toolCallId,
                toolName = toolName,
                input = argsJson,
                output = emptyList(),
                metadata = GoogleThoughtMetadata(
                    thoughtSignature = part["thoughtSignature"]?.jsonPrimitive?.contentOrNull,
                ).toMetadata(),
            )
        }

        part.containsKey("toolCall") -> {
            val toolCall = part["toolCall"]!!.jsonObject
            UIMessagePart.ServerTool(
                toolCallId = toolCall["id"]?.jsonPrimitive?.contentOrNull
                    ?: "$responseId:server-tool-$index",
                toolName = toolCall["toolType"]?.jsonPrimitive?.contentOrNull ?: "",
                input = toolCall["args"],
                status = ServerToolStatus.IN_PROGRESS,
                metadata = ServerToolMetadata(
                    protocol = ServerToolProtocol.GOOGLE_GENERATE_CONTENT,
                    call = part,
                    callIndex = index,
                ).toMetadata(),
            )
        }

        part.containsKey("toolResponse") -> {
            val toolResponse = part["toolResponse"]!!.jsonObject
            UIMessagePart.ServerTool(
                toolCallId = toolResponse["id"]?.jsonPrimitive?.contentOrNull
                    ?: "$responseId:server-tool-$index",
                toolName = toolResponse["toolType"]?.jsonPrimitive?.contentOrNull ?: "",
                output = toolResponse["response"],
                status = ServerToolStatus.COMPLETED,
                metadata = ServerToolMetadata(
                    protocol = ServerToolProtocol.GOOGLE_GENERATE_CONTENT,
                    result = part,
                    resultIndex = index,
                ).toMetadata(),
            )
        }
        part.containsKey("inlineData") -> {
            val inlineData = part["inlineData"]!!.jsonObject
            val mimeType = inlineData["mimeType"]?.jsonPrimitive?.contentOrNull ?: "image/png"
            require(mimeType.startsWith("image/")) { "Only image mime type is supported" }
            if (part["thought"]?.jsonPrimitive?.booleanOrNull == true) {
                UIMessagePart.Reasoning("[Draft Image]\n", Clock.System.now(), null)
            } else {
                UIMessagePart.Image(
                    url = "data:$mimeType;base64,${inlineData["data"]?.jsonPrimitive?.contentOrNull ?: ""}",
                    metadata = part.toGoogleThoughtMetadata(),
                )
            }
        }
        else -> {
            Log.w(TAG, "parsePart: skipping unrecognized part, keys=${part.keys}")
            null
        }
    }

    private fun parseAnnotations(metadata: JsonObject?): List<UIMessageAnnotation> =
        metadata?.get("groundingChunks")?.jsonArray.orEmpty().mapNotNull { chunk ->
            val web = chunk.jsonObject["web"]?.jsonObject ?: return@mapNotNull null
            val url = web["uri"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val title = web["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            UIMessageAnnotation.UrlCitation(title, url)
        }

    private class GoogleStreamState {
        private var sequence = 0
        private var textId: String? = null
        private var reasoningId: String? = null
        private var imageId: String? = null
        private val openToolIds = linkedSetOf<String>()

        /** Last emitted args payload per tool id (replace-vs-append decision). */
        private val lastArgsByToolId = mutableMapOf<String, String>()

        fun append(message: UIMessage, responseId: String): List<StreamChunk> = buildList {
            message.parts.forEachIndexed { partIndex, part ->
                when (part) {
                    is UIMessagePart.Text -> if (part.text.isNotEmpty()) {
                        addAll(closeReasoning()); addAll(closeImage()); addAll(closeTools())
                        val id = textId ?: nextId(responseId, "text").also {
                            textId = it; add(StreamChunk.TextStart(it, part.metadata))
                        }
                        add(StreamChunk.TextDelta(id, part.text, part.metadata))
                    } else if (part.metadata != null) {
                        // Gemini puts a text turn's thoughtSignature on a final part with empty
                        // text: it joins the open text part, so it is sent back with that text.
                        textId?.let { add(StreamChunk.TextDelta(it, "", part.metadata)) }
                    }
                    is UIMessagePart.Reasoning -> if (part.reasoning.isNotEmpty() || part.metadata != null) {
                        addAll(closeText()); addAll(closeImage()); addAll(closeTools())
                        val id = reasoningId ?: nextId(responseId, "reasoning").also {
                            reasoningId = it; add(StreamChunk.ReasoningStart(it, part.metadata))
                        }
                        add(StreamChunk.ReasoningDelta(id, part.reasoning, part.metadata))
                    }
                    is UIMessagePart.Tool -> {
                        addAll(closeText()); addAll(closeReasoning()); addAll(closeImage())
                        // Phase 11.2 - even the defensive blank-id path is position-stable
                        // so repeated events cannot split one logical call.
                        val id = part.toolCallId.ifBlank { "$responseId:tool-$partIndex" }
                        if (openToolIds.add(id)) add(StreamChunk.ToolCallStart(id, part.toolName, part.metadata))
                        if (part.input.isNotEmpty()) {
                            // Gemini's cumulative dialect re-sends the FULL args
                            // object on every event (the value grows in place, so a string
                            // suffix cannot express it): when the incoming payload is complete
                            // JSON and we already have accumulated args, the new payload
                            // REPLACES the call's args. Fragmented dialects (payloads that do
                            // not parse standalone) keep the append path.
                            val previous = lastArgsByToolId[id].orEmpty()
                            // Shared guard: replace only when both
                            // sides are complete JSON objects (true cumulative re-send); a
                            // fragment that merely parses standalone must keep appending.
                            val replace = me.rerere.ai.util.shouldReplaceToolArgs(previous, part.input, json)
                            lastArgsByToolId[id] = if (replace) part.input else previous + part.input
                            add(
                                StreamChunk.ToolCallDelta(
                                    id,
                                    inputDelta = part.input,
                                    metadata = part.metadata,
                                    replace = replace,
                                ),
                            )
                        }
                    }
                    is UIMessagePart.ServerTool -> {
                        addAll(closeText()); addAll(closeReasoning()); addAll(closeImage()); addAll(
                            closeTools()
                        )
                        if (part.status == ServerToolStatus.IN_PROGRESS) {
                            add(
                                StreamChunk.ServerToolStart(
                                    id = part.toolCallId,
                                    toolName = part.toolName,
                                    input = part.input,
                                    metadata = part.metadata,
                                )
                            )
                        } else {
                            add(
                                StreamChunk.ServerToolEnd(
                                    id = part.toolCallId,
                                    input = part.input,
                                    output = part.output,
                                    status = part.status,
                                    metadata = part.metadata,
                                )
                            )
                        }
                    }
                    is UIMessagePart.Image -> {
                        addAll(closeText()); addAll(closeReasoning()); addAll(closeTools())
                        // A part with its own "data:" header is a whole new image. Counting images
                        // per event missed two images sent in two events, which were glued into one.
                        if (part.url.startsWith("data:")) addAll(closeImage())
                        val id = imageId ?: nextId(responseId, "image").also {
                            imageId = it
                            add(StreamChunk.ImageStart(
                                id = it,
                                mimeType = part.url.substringAfter("data:").substringBefore(";base64,"),
                                metadata = part.metadata,
                            ))
                        }
                        add(StreamChunk.ImageDelta(id, part.url.substringAfter(";base64,", part.url), part.metadata))
                    }
                    else -> Unit
                }
            }
            if (message.annotations.isNotEmpty()) add(StreamChunk.Annotations(message.annotations))
        }

        fun finish(reason: String?, responseId: String, model: String): List<StreamChunk> = buildList {
            addAll(closeText()); addAll(closeReasoning()); addAll(closeImage()); addAll(closeTools())
            add(StreamChunk.Finish(reason, responseId, model))
        }

        private fun closeText() = textId?.let { textId = null; listOf(StreamChunk.TextEnd(it)) }.orEmpty()
        private fun closeReasoning() = reasoningId?.let {
            reasoningId = null; listOf(StreamChunk.ReasoningEnd(it))
        }.orEmpty()
        private fun closeImage() = imageId?.let { imageId = null; listOf(StreamChunk.ImageEnd(it)) }.orEmpty()
        private fun closeTools() = openToolIds.toList().map { StreamChunk.ToolCallEnd(it) }.also {
            openToolIds.clear()
        }
        private fun nextId(responseId: String, kind: String): String =
            "$responseId:$kind-${++sequence}"
    }

    private fun JsonObject.toGoogleThoughtMetadata() =
        this["thoughtSignature"]?.jsonPrimitive?.contentOrNull?.let {
            GoogleThoughtMetadata(thoughtSignature = it).toMetadata()
        }
}

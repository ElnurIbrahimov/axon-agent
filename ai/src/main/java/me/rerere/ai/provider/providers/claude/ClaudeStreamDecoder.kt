package me.rerere.ai.provider.providers.claude

import android.util.Log
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.merge
import me.rerere.ai.provider.stream.DecodeResult
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.provider.stream.StreamChunkDecoder
import me.rerere.ai.ui.ClaudeReasoningMetadata
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.json
import me.rerere.ai.util.parseErrorDetail
import me.rerere.common.http.jsonPrimitiveOrNull

private const val TAG = "ClaudeStreamDecoder"

internal class ClaudeStreamDecoder : StreamChunkDecoder {
    private val blocks = mutableMapOf<Int, ClaudeStreamBlock>()

    /**
     * Thinking-signature fragments accumulate per content
     * block. Hosts may split the signature across several signature_delta events; emitting
     * only the last fragment corrupted the persisted replay signature (400 on the next tool
     * turn, after Anthropic verifies it).
     */
    private val signatureByIndex = mutableMapOf<Int, StringBuilder>()
    private var responseId: String? = null
    private var responseModel: String? = null
    private var finishReason: String? = null

    /** Usage so far in this stream; Claude splits it across message_start and message_delta. */
    private var usage: TokenUsage? = null
    private var finished = false

    /**
     * Anthropic streams web-search citations as
     * `citations_delta` events. The decoder had no branch for them, so every citation a
     * web-search turn paid for was discarded and the answer rendered without sources.
     */
    private val citations = mutableListOf<UIMessageAnnotation.UrlCitation>()

    /** [StreamChunkDecoder.sawTerminalMarker] bookkeeping. */
    private var doneSeen = false
    private var messageStopSeen = false

    override fun accept(event: SseEvent): DecodeResult {
        if (finished) return DecodeResult(completed = true)
        // Trim before comparing: gateways pad the sentinel ("[DONE] ").
        if (event.data.trim() == "[DONE]") {
            doneSeen = true
            return DecodeResult(finish(), completed = true)
        }

        val dataJson = json.parseToJsonElement(event.data).jsonObject
        // Gateways that drop the SSE "event:" line still send the type in the data; without this
        // fallback every event was ignored and the reply came back empty.
        val type = event.event ?: dataJson["type"]?.jsonPrimitive?.contentOrNull
        if (type == "error") {
            // Anthropic streaming errors carry a typed error and no HTTP status. Map the
            // deterministic client-error types so the retry guards stop retrying them;
            // unknown types stay status-less (retryable), matching server behaviour.
            val errorPayload = dataJson["error"] ?: dataJson
            val typeName = (errorPayload as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull
            val statusByType = mapOf(
                "invalid_request_error" to 400,
                "authentication_error" to 401,
                "permission_error" to 403,
                "not_found_error" to 404,
                "request_too_large" to 413,
                // The transient types were left status-less
                // ("unknown -> retryable"), which the in-provider retry treats as retryable but
                // cross-provider failover cannot see: failoverReasonFor reads
                // HttpException.statusCode from the cause chain, so a rate-limited or
                // overloaded primary ended the turn even with a healthy fallback configured.
                "rate_limit_error" to 429,
                "overloaded_error" to 529,
            )
            throw errorPayload.parseErrorDetail(typeName?.let(statusByType::get))
        }
        // Anthropic's keep-alive: nothing to show, but proof the server is still working.
        if (type == "ping") return DecodeResult(listOf(StreamChunk.Heartbeat))

        (dataJson["message"] as? JsonObject)?.let { message ->
            responseId = message["id"]?.jsonPrimitive?.contentOrNull ?: responseId
            responseModel = message["model"]?.jsonPrimitive?.contentOrNull ?: responseModel
            // message_start: thinking the binding check dropped or let through (first-party only).
            claudeInputTransformationsSummary(message["input_transformations"])?.let {
                Log.w(TAG, "input_transformations: $it")
            }
        }
        dataJson["delta"]?.jsonObject?.get("stop_reason")?.jsonPrimitive?.contentOrNull?.let {
            finishReason = it
            // A refusal is a deterministic block (no in-place retry; failover may take it).
            me.rerere.ai.provider.stream.ContentBlockedException.fromFinishReason(it)?.let { blocked -> throw blocked }
        }

        val chunks = buildList {
            parseClaudeUsage(dataJson)?.let { reported ->
                // Claude never sends a total, and each event carries only part of the usage
                // (input in message_start, final output in message_delta): total what is known.
                val merged = usage.merge(reported).let { it.copy(totalTokens = it.promptTokens + it.completionTokens) }
                usage = merged
                add(StreamChunk.Usage(merged))
            }
            val index = dataJson["index"]?.jsonPrimitive?.intOrNull
            val contentBlock = dataJson["content_block"]?.jsonObject

            if (type == "content_block_start" && index != null && contentBlock != null) {
                val kind = contentBlock["type"]?.jsonPrimitive?.contentOrNull ?: ""
                val blockId = contentBlock["id"]?.jsonPrimitive?.contentOrNull
                    ?: contentBlock["tool_use_id"]?.jsonPrimitive?.contentOrNull
                    ?: "${responseId ?: event.id ?: "response"}:block-$index"
                val metadata = when (kind) {
                    "thinking" -> contentBlock["signature"]?.jsonPrimitive?.contentOrNull?.let {
                        signatureByIndex[index] = StringBuilder(it)
                        ClaudeReasoningMetadata(signature = it).toMetadata()
                    }
                    // Redacted blocks carry their payload at content_block_start; keep it
                    // so the block can be replayed verbatim on the next tool turn.
                    "redacted_thinking" -> contentBlock["data"]?.jsonPrimitive?.contentOrNull?.let {
                        ClaudeReasoningMetadata(redactedData = it).toMetadata()
                    }
                    else -> null
                }
                blocks[index] = ClaudeStreamBlock(kind, blockId, metadata)
                when (kind) {
                    "text" -> add(StreamChunk.TextStart(blockId))
                    "thinking", "redacted_thinking" -> add(StreamChunk.ReasoningStart(blockId, metadata))
                    "tool_use" -> {
                        add(StreamChunk.ToolCallStart(
                            id = blockId,
                            toolName = contentBlock["name"]?.jsonPrimitive?.contentOrNull ?: "",
                        ))
                        val input = contentBlock["input"]?.jsonObject
                        if (input != null && input.isNotEmpty()) {
                            add(StreamChunk.ToolCallDelta(
                                id = blockId,
                                inputDelta = json.encodeToString(input),
                            ))
                        }
                    }
                    else -> if (kind.isClaudeServerToolUseType()) {
                        add(StreamChunk.ServerToolStart(
                            id = blockId,
                            toolName = contentBlock["name"]?.jsonPrimitive?.contentOrNull ?: "",
                            input = contentBlock["input"],
                            metadata = ServerToolMetadata(
                                protocol = ServerToolProtocol.ANTHROPIC_MESSAGES,
                                call = contentBlock,
                                callIndex = index,
                            ).toMetadata(),
                        ))
                    } else if (kind.isClaudeServerToolResultType()) {
                        val output = contentBlock["content"]
                        add(StreamChunk.ServerToolEnd(
                            id = blockId,
                            output = output,
                            status = if (output.isClaudeServerToolError()) {
                                ServerToolStatus.FAILED
                            } else {
                                ServerToolStatus.COMPLETED
                            },
                            metadata = ServerToolMetadata(
                                protocol = ServerToolProtocol.ANTHROPIC_MESSAGES,
                                result = contentBlock,
                                resultIndex = index,
                            ).toMetadata(),
                        ))
                    }
                }
            }

            if (type == "content_block_delta" && index != null) {
                val delta = dataJson["delta"]?.jsonObject ?: JsonObject(emptyMap())
                val deltaType = delta["type"]?.jsonPrimitive?.contentOrNull
                // A host that skips content_block_start (common behind
                // OpenAI-compatible proxies and on resumed streams) used to abort the whole
                // reply with "Unknown content block index". Text deltas are real tokens:
                // synthesize the block and its TextStart. Deltas we cannot interpret (tool
                // fragments with no id/name) are ignored instead of killing the stream.
                val block = blocks[index] ?: run {
                    if (deltaType != "text_delta") {
                        Log.w(TAG, "content_block_delta without a start for index $index ($deltaType) ignored")
                        return@buildList
                    }
                    val synthesizedId = "${responseId ?: event.id ?: "response"}:orphan-$index"
                    Log.w(TAG, "content_block_delta without a start for index $index; synthesizing text block")
                    ClaudeStreamBlock("text", synthesizedId, null).also {
                        blocks[index] = it
                        add(StreamChunk.TextStart(synthesizedId))
                    }
                }
                when (delta["type"]?.jsonPrimitive?.contentOrNull) {
                    "text_delta" -> add(StreamChunk.TextDelta(
                        block.id,
                        delta["text"]?.jsonPrimitive?.contentOrNull ?: "",
                    ))
                    "thinking_delta" -> add(StreamChunk.ReasoningDelta(
                        block.id,
                        delta["thinking"]?.jsonPrimitive?.contentOrNull ?: "",
                        block.metadata,
                    ))
                    "signature_delta" -> {
                        val metadata = delta["signature"]?.jsonPrimitive?.contentOrNull?.let { fragment ->
                            // Append to this block's accumulated
                            // signature instead of replacing it (a split signature used to
                            // persist only the last fragment).
                            val accumulated = signatureByIndex.getOrPut(index) { StringBuilder() }
                            accumulated.append(fragment)
                            ClaudeReasoningMetadata(signature = accumulated.toString()).toMetadata()
                        }
                        blocks[index] = block.copy(metadata = metadata ?: block.metadata)
                        add(StreamChunk.ReasoningDelta(block.id, "", metadata))
                    }
                    "citations_delta" -> {
                        val citation = delta["citation"]?.jsonObject
                        val url = citation?.get("url")?.jsonPrimitive?.contentOrNull
                        val title = citation?.get("title")?.jsonPrimitive?.contentOrNull
                        if (!url.isNullOrBlank() && citations.none { it.url == url }) {
                            citations += UIMessageAnnotation.UrlCitation(
                                title = title?.takeIf { it.isNotBlank() } ?: url,
                                url = url,
                            )
                        }
                    }
                    "input_json_delta" -> {
                        val partialJson = delta["partial_json"]?.jsonPrimitive?.contentOrNull ?: ""
                        if (block.kind.isClaudeServerToolUseType()) {
                            add(StreamChunk.ServerToolInputDelta(block.id, partialJson))
                        } else {
                            add(StreamChunk.ToolCallDelta(id = block.id, inputDelta = partialJson))
                        }
                    }
                }
            }

            if (type == "content_block_stop" && index != null) {
                // An orphan stop has nothing to end; ignore it.
                val block = blocks.remove(index)
                if (block == null) {
                    Log.w(TAG, "content_block_stop without a start for index $index ignored")
                } else {
                    signatureByIndex.remove(index)
                    endBlock(block)?.let(::add)
                }
            }
        }

        return if (type == "message_stop") {
            messageStopSeen = true
            DecodeResult(chunks + finish(), completed = true)
        } else {
            DecodeResult(chunks)
        }
    }

    override fun onClosed(): List<StreamChunk> = finish()

    /** stop_reason, message_stop or [DONE] closes the stream legitimately. */
    override val sawTerminalMarker: Boolean
        get() = finishReason != null || messageStopSeen || doneSeen

    private fun finish(): List<StreamChunk> {
        if (finished) return emptyList()
        finished = true
        return buildList {
            blocks.values.mapNotNull(::endBlock).forEach(::add)
            blocks.clear()
            signatureByIndex.clear()
            if (citations.isNotEmpty()) {
                add(StreamChunk.Annotations(citations.toList()))
                citations.clear()
            }
            add(StreamChunk.Finish(finishReason, responseId, responseModel))
        }
    }

    private fun endBlock(block: ClaudeStreamBlock): StreamChunk? = when (block.kind) {
        "text" -> StreamChunk.TextEnd(block.id)
        "thinking", "redacted_thinking" -> StreamChunk.ReasoningEnd(block.id, block.metadata)
        "tool_use" -> StreamChunk.ToolCallEnd(block.id)
        else -> if (block.kind.isClaudeServerToolUseType()) {
            StreamChunk.ServerToolInputEnd(block.id)
        } else {
            null
        }
    }

    private data class ClaudeStreamBlock(
        val kind: String,
        val id: String,
        val metadata: JsonObject? = null,
    )
}

/**
 * Token usage of a Messages response or stream event: the top-level `usage`, or the one inside
 * `message` (message_start). The cache counts are read leniently: a gateway that sends something
 * other than a number there counts as zero instead of failing the reply.
 */
internal fun parseClaudeUsage(bodyJson: JsonObject?): TokenUsage? {
    if (bodyJson == null) return null

    // 回退到标准 usage 字段. `"usage": null` (some relays send it on delta events) counts as absent.
    val usageJson = bodyJson["usage"] as? JsonObject
        ?: (bodyJson["message"] as? JsonObject)?.get("usage") as? JsonObject
        ?: return null
    val inputTokens = usageJson["input_tokens"]?.jsonPrimitive?.intOrNull ?: 0
    val cachedInputTokens = usageJson["cache_read_input_tokens"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
    val cachedCreationTokens = usageJson["cache_creation_input_tokens"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
    val completionTokens = usageJson["output_tokens"]?.jsonPrimitive?.intOrNull ?: 0
    val promptTokens = inputTokens + cachedInputTokens + cachedCreationTokens
    return TokenUsage(
        promptTokens = promptTokens,
        completionTokens = completionTokens,
        totalTokens = promptTokens + completionTokens,
        cachedTokens = cachedInputTokens,
        // Surfaced so cost accounting can flag the write-token premium.
        cacheWriteTokens = cachedCreationTokens,
        reasoningTokens = (usageJson["output_tokens_details"] as? JsonObject)
            ?.get("thinking_tokens")?.jsonPrimitive?.intOrNull ?: 0,
        cacheWrite1hTokens = (usageJson["cache_creation"] as? JsonObject)
            ?.get("ephemeral_1h_input_tokens")?.jsonPrimitive?.intOrNull ?: 0,
        // OpenRouter's Anthropic-protocol endpoint reports the generation cost in the
        // same usage object (usage.cost, USD); native Anthropic omits the field.
        cost = usageJson["cost"]?.jsonPrimitive?.doubleOrNull,
    )
}

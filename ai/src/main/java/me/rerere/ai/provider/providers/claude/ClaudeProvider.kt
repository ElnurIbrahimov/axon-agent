package me.rerere.ai.provider.providers.claude

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.merge
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.provider.stream.SseStream
import me.rerere.ai.provider.stream.sseChunkFlow
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.ClaudeReasoningMetadata
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.handleTextGenerationResult
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.awaitCredentialSafe
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.markFailedForHttpStatus
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.configureSessionHeaders
import me.rerere.ai.util.encodeBase64
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.httpErrorFromResponse
import me.rerere.ai.util.redactSecrets
import me.rerere.ai.util.toHeaders
import me.rerere.common.android.Logging
import me.rerere.common.crypto.sha256Hex
import me.rerere.common.http.await
import me.rerere.common.http.getByKey
import me.rerere.common.http.jsonPrimitiveOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import kotlin.time.Clock

private const val TAG = "ClaudeProvider"
private const val ANTHROPIC_VERSION = "2023-06-01"
private const val CLAUDE_PAUSE_TURN = "pause_turn"
private const val MAX_PAUSE_TURN_CONTINUATIONS = 5

internal suspend fun generateClaudeWithPauseTurn(
    messages: List<UIMessage>,
    model: Model,
    maxContinuations: Int = MAX_PAUSE_TURN_CONTINUATIONS,
    request: suspend (List<UIMessage>) -> TextGenerationResult,
): TextGenerationResult {
    require(maxContinuations >= 0) { "maxContinuations must be non-negative" }

    var requestMessages = messages
    var combinedMessage = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
    var combinedUsage: TokenUsage? = null
    var nextServerToolBlockIndex = 0

    repeat(maxContinuations + 1) { continuationCount ->
        val rawResult = request(requestMessages)
        val result = rawResult.copy(
            message = rawResult.message.rebaseClaudeServerToolIndexes(nextServerToolBlockIndex),
        )
        result.message.maxClaudeServerToolIndex()?.let { maxIndex ->
            nextServerToolBlockIndex = maxOf(nextServerToolBlockIndex, maxIndex + 1)
        }
        combinedMessage = listOf(combinedMessage)
            .handleTextGenerationResult(result, model)
            .last()
        combinedUsage = combinedUsage.sum(result.usage)

        if (result.finishReason != CLAUDE_PAUSE_TURN || continuationCount == maxContinuations) {
            return result.copy(
                message = combinedMessage.copy(usage = combinedUsage),
                usage = combinedUsage,
            )
        }

        // pause_turn 要求原样回放当前 assistant 响应，不能额外插入 "Continue" user 消息。
        requestMessages = requestMessages.handleTextGenerationResult(result, model)
    }

    error("unreachable")
}

internal fun streamClaudeWithPauseTurn(
    messages: List<UIMessage>,
    model: Model,
    maxContinuations: Int = MAX_PAUSE_TURN_CONTINUATIONS,
    request: (List<UIMessage>) -> Flow<StreamChunk>,
): Flow<StreamChunk> = flow {
    require(maxContinuations >= 0) { "maxContinuations must be non-negative" }

    var requestMessages = messages
    var completedUsage: TokenUsage? = null
    var nextServerToolBlockIndex = 0

    repeat(maxContinuations + 1) { continuationCount ->
        val handler = StreamChunkHandler(model)
        var responseMessages = requestMessages
        var passUsage: TokenUsage? = null
        var finish: StreamChunk.Finish? = null
        val responseIndexOffset = nextServerToolBlockIndex

        request(requestMessages).collect { rawChunk ->
            val chunk = rawChunk.rebaseClaudeServerToolIndexes(responseIndexOffset)
            chunk.maxClaudeServerToolIndex()?.let { maxIndex ->
                nextServerToolBlockIndex = maxOf(nextServerToolBlockIndex, maxIndex + 1)
            }
            responseMessages = handler.handle(responseMessages, chunk)
            when (chunk) {
                is StreamChunk.Usage -> {
                    passUsage = passUsage.merge(chunk.usage)
                    completedUsage.sum(passUsage)?.let { emit(StreamChunk.Usage(it)) }
                }

                is StreamChunk.Finish -> {
                    finish = chunk
                    if (chunk.finishReason != CLAUDE_PAUSE_TURN ||
                        continuationCount == maxContinuations
                    ) {
                        emit(chunk)
                    }
                }

                else -> emit(chunk)
            }
        }

        if (finish?.finishReason != CLAUDE_PAUSE_TURN || continuationCount == maxContinuations) {
            return@flow
        }

        completedUsage = completedUsage.sum(passUsage)
        requestMessages = responseMessages
    }
}

/**
 * Claude content block index 只在单次响应内有效。pause_turn 会把多次响应合并为一个逻辑
 * assistant turn，因此在合并前将后续响应的 server tool index 偏移到同一序号空间。
 */
private fun UIMessage.rebaseClaudeServerToolIndexes(offset: Int): UIMessage = copy(
    parts = parts.map { part ->
        if (part !is UIMessagePart.ServerTool) return@map part
        part.copy(metadata = part.metadata.rebaseClaudeServerToolIndexes(offset))
    },
)

private fun StreamChunk.rebaseClaudeServerToolIndexes(offset: Int): StreamChunk = when (this) {
    is StreamChunk.ServerToolStart -> copy(metadata = metadata.rebaseClaudeServerToolIndexes(offset))
    is StreamChunk.ServerToolEnd -> copy(metadata = metadata.rebaseClaudeServerToolIndexes(offset))
    else -> this
}

private fun JsonObject?.rebaseClaudeServerToolIndexes(offset: Int): JsonObject? {
    if (this == null) return null
    val metadata = runCatching {
        json.decodeFromJsonElement<ServerToolMetadata>(this)
    }.getOrNull()?.takeIf { it.protocol == ServerToolProtocol.ANTHROPIC_MESSAGES }
        ?: return this
    if (metadata.callIndex == null && metadata.resultIndex == null) return this
    return JsonObject(this + metadata.rebaseIndexes(offset).toMetadata())
}

private fun ServerToolMetadata.rebaseIndexes(offset: Int): ServerToolMetadata = copy(
    callIndex = callIndex?.plus(offset),
    resultIndex = resultIndex?.plus(offset),
)

private fun UIMessage.maxClaudeServerToolIndex(): Int? = parts
    .filterIsInstance<UIMessagePart.ServerTool>()
    .mapNotNull { part ->
        part.metadataAs<ServerToolMetadata>()
            ?.takeIf { it.protocol == ServerToolProtocol.ANTHROPIC_MESSAGES }
            ?.maxIndex()
    }
    .maxOrNull()

private fun StreamChunk.maxClaudeServerToolIndex(): Int? {
    val metadata = when (this) {
        is StreamChunk.ServerToolStart -> metadata
        is StreamChunk.ServerToolEnd -> metadata
        else -> null
    } ?: return null
    return runCatching {
        json.decodeFromJsonElement<ServerToolMetadata>(metadata)
    }.getOrNull()?.takeIf { it.protocol == ServerToolProtocol.ANTHROPIC_MESSAGES }?.maxIndex()
}

private fun ServerToolMetadata.maxIndex(): Int? = listOfNotNull(callIndex, resultIndex).maxOrNull()

internal fun TokenUsage?.sum(other: TokenUsage?): TokenUsage? {
    if (this == null) return other
    if (other == null) return this
    return TokenUsage(
        promptTokens = promptTokens + other.promptTokens,
        completionTokens = completionTokens + other.completionTokens,
        cachedTokens = cachedTokens + other.cachedTokens,
        totalTokens = totalTokens + other.totalTokens,
        // Multi-pass (pause_turn) responses dropped the
        // cache-write premium and any provider-reported cost from every pass after the
        // first; both must carry through the sum.
        cacheWriteTokens = cacheWriteTokens + other.cacheWriteTokens,
        reasoningTokens = reasoningTokens + other.reasoningTokens,
        cacheWrite1hTokens = cacheWrite1hTokens + other.cacheWrite1hTokens,
        cost = listOfNotNull(cost, other.cost).takeIf { it.isNotEmpty() }?.sum(),
    )
}

// Minimax's /anthropic/v1/models returns `{"data": null}` (and the OpenAI-shape
// /v1/models returns `{"object":"","data":null}`) even with a valid API key,
// despite their public OpenAPI spec documenting the OpenAI-compat list shape.
// The endpoint is effectively unimplemented on their side. Surface their
// documented model lineup in the "Available Models" picker so users can pick
// which one(s) to add — the list is RETURNED FROM listModels, not seeded into
// the user's saved provider state.
//
// Source: https://platform.minimax.io/docs/api-reference/models/openai/list-models
// + the published model table on the Minimax models page.
private val MINIMAX_FALLBACK_MODELS = listOf(
    "MiniMax-M2.7",
    "MiniMax-M2.7-highspeed",
    "MiniMax-M2.5",
    "MiniMax-M2.5-highspeed",
    "MiniMax-M2.1",
    "MiniMax-M2.1-highspeed",
    "MiniMax-M2",
).map { Model(modelId = it, displayName = it) }

private const val MIN_CLASSIC_THINKING_BUDGET = 1_024

/** Stands in for an attachment this provider cannot carry. */
private const val UNSUPPORTED_ATTACHMENT_PLACEHOLDER =
    "[an audio or video attachment was removed: this model cannot read it]"

class ClaudeProvider(private val client: OkHttpClient, context: Context? = null) : Provider<ProviderSetting.Claude> {
    private val keyRoulette = if (context != null) KeyRoulette.lru(context) else KeyRoulette.default()

    /**
     * Thinking a Claude-protocol host refused as bound to a different conversation, by
     * [claudeThinkingKey]. Later requests leave it out, so a chat whose history changed under its
     * thinking pays the refusal once instead of on every request. Kept for the process (the most
     * recent [MAX_REFUSED_THINKING]); after a restart one refusal finds them again.
     */
    private val refusedThinking = object : LinkedHashMap<String, Unit>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?): Boolean = size > MAX_REFUSED_THINKING
    }

    private fun withoutRefusedThinking(messages: List<UIMessage>): List<UIMessage> {
        val keys = synchronized(refusedThinking) {
            if (refusedThinking.isEmpty()) return messages
            refusedThinking.keys.toSet()
        }
        return messages.withoutThinking(keys)
    }

    private fun rememberRefusedThinking(messages: List<UIMessage>) {
        val keys = messages.flatMap { it.parts }.filterIsInstance<UIMessagePart.Reasoning>().mapNotNull { it.claudeThinkingKey() }
        synchronized(refusedThinking) { keys.forEach { refusedThinking[it] = Unit } }
    }

    /**
     * The provider + model pairs Anthropic refused `thinking.block_binding` or its beta for (see
     * [isClaudeBlockBindingRejection]): their requests leave both out, as they went before the field
     * existed. Kept for the process; after a restart one refusal finds them again.
     */
    private val bindingRefused: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun bindingKey(providerSetting: ProviderSetting.Claude, modelId: String) = "${providerSetting.id}|$modelId"

    override suspend fun listModels(providerSetting: ProviderSetting.Claude): List<Model> =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                // Anthropic pages the list (default 20); 1000 is its maximum.
                .url("${providerSetting.baseUrl}/models?limit=1000")
                .addHeader("x-api-key", keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()))
                .addHeader("anthropic-version", ANTHROPIC_VERSION)
                .get()
                .build()

            // Phase 11.3 - suspend-friendly await; execute() blocked the IO thread and
            // was not cancellable with the surrounding coroutine.
            val response = client.awaitCredentialSafe(request)
            // A failure body lands in a toast and the connection-test sheet: read only the
            // small error slice of it, never the full list allowance.
            if (!response.isSuccessful) {
                error("Failed to get models: ${response.code} ${me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.ERROR_BYTES)}")
            }
            val bodyStr = me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.LIST_BYTES)

            val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
            // `as? JsonArray` handles both an absent `data` key (Kotlin null)
            // and a JSON `null` value (JsonNull, which is a non-null Kotlin
            // object that throws if you call `.jsonArray` on it). The latter
            // surfaces e.g. when a user mis-types a Claude-shape provider at
            // an OpenAI URL like https://api.minimax.io/v1 — Minimax responds
            // 200 with `{"base_resp": {...}}` and we'd crash here otherwise.
            val data = bodyJson["data"] as? JsonArray
            if (data == null) {
                val baseResp = bodyJson["base_resp"] as? JsonObject
                val statusCode = baseResp?.get("status_code")?.jsonPrimitive?.intOrNull
                if (statusCode != null && statusCode != 0) {
                    val msg = baseResp["status_msg"]?.jsonPrimitive?.contentOrNull
                    error("Failed to get models: ${msg ?: "status_code=$statusCode"}")
                }
                val errMsg = (bodyJson["error"] as? JsonObject)?.get("message")
                    ?.jsonPrimitive?.contentOrNull
                if (errMsg != null) {
                    error("Failed to get models: $errMsg")
                }
                if (providerSetting.baseUrl.contains("api.minimax.io", ignoreCase = true)) {
                    return@withContext MINIMAX_FALLBACK_MODELS
                }
                return@withContext emptyList()
            }

            data.mapNotNull { modelJson ->
                val modelObj = modelJson.jsonObject
                val id = modelObj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val displayName = modelObj["display_name"]?.jsonPrimitive?.contentOrNull ?: id

                Model(
                    modelId = id,
                    displayName = displayName,
                )
            }
        }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams
    ): Flow<ImageGenerationItem> {
        error("Claude provider does not support image generation")
    }

    /**
     * Balance readout for Claude-shaped gateways (x-api-key auth); the
     * settings editor already exposed the balance option for this shape, and the readout
     * used to early-return for anything but OpenAI.
     */
    override suspend fun getBalance(providerSetting: ProviderSetting.Claude): String = withContext(Dispatchers.IO) {
        val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString())
        val url = if (providerSetting.balanceOption.apiPath.startsWith("http")) {
            providerSetting.balanceOption.apiPath
        } else {
            "${providerSetting.baseUrl}${providerSetting.balanceOption.apiPath}"
        }
        val request = Request.Builder()
            .url(url)
            .addHeader("x-api-key", key)
            .addHeader("anthropic-version", ANTHROPIC_VERSION)
            .get()
            .build()
        // The key must not follow a redirect to another host (awaitCredentialSafe).
        val response = client.awaitCredentialSafe(request)
        if (!response.isSuccessful) {
            error("Failed to get balance: ${response.code} ${me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.ERROR_BYTES)}")
        }
        val bodyStr = me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.LIST_BYTES)
        val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
        val value = bodyJson.getByKey(providerSetting.balanceOption.resultPath)
        val digitalValue = value.toFloatOrNull()
        if (digitalValue != null) {
            String.format(java.util.Locale.US, "%.2f", digitalValue)
        } else {
            value
        }
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): TextGenerationResult = withContext(Dispatchers.IO) {
        generateClaudeWithPauseTurn(messages, params.model) { requestMessages ->
            generateTextOnce(providerSetting, requestMessages, params)
        }
    }

    private suspend fun generateTextOnce(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        // Thinking refused earlier stays out (see refusedThinking).
        val sentMessages = withoutRefusedThinking(messages)
        var keepThinkingLevel = sentMessages !== messages
        val requestBody = buildMessageRequest(providerSetting, sentMessages, params, stream = false, keepThinkingLevel = keepThinkingLevel)
        // Capture the chosen key so a rejecting response can park it in
        // the shared failed-key store (this pool had no marking at all: a dead key kept
        // being handed out while ChatCompletionsAPI's keys were already parked).
        // Full-protocol round - affinity: one conversation stays on one account.
        val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString(), params.sessionId)

        if (Logging.isDebugLoggingEnabled()) {
            Log.i(TAG, "generateText: ${json.encodeToString(redactSecrets(requestBody))}")
        }

        var response = client.newCall(messagesRequest(providerSetting, params, key, requestBody)).await()
        // readCappedString CLOSES the response, so the capped
        // error body is read exactly ONCE and reused for both the retry predicate and the
        // final throw. The previous second read on the same (already closed) response threw
        // IllegalStateException: closed, losing status/body and the retry+parking classification.
        fun errorBodyOf(reply: okhttp3.Response): String? =
            if (!reply.isSuccessful) {
                me.rerere.ai.util.HttpBodyLimit.readCappedString(reply, me.rerere.ai.util.HttpBodyLimit.ERROR_BYTES)
            } else {
                null
            }
        var errorBody: String? = errorBodyOf(response)
        // Anthropic refused the binding field or its beta (an account, model or endpoint without
        // them): the same request once more without them, and none for this model from then on.
        if (errorBody != null && requestBody.carriesClaudeBlockBinding() && isClaudeBlockBindingRejection(response.code, errorBody)) {
            Log.w(TAG, "generateText: thinking.block_binding refused for ${params.model.modelId}; retrying without it")
            bindingRefused += bindingKey(providerSetting, params.model.modelId)
            val unboundBody = buildMessageRequest(providerSetting, sentMessages, params, stream = false, keepThinkingLevel = keepThinkingLevel)
            response = client.newCall(messagesRequest(providerSetting, params, key, unboundBody)).await()
            errorBody = errorBodyOf(response)
        }
        // Some Anthropic-compatible backends reject the 64k default with a
        // 400 naming max_tokens; retry once with a conservative ceiling so the provider
        // stays usable without the user hand-tuning the limit.
        var sentParams = params
        if (errorBody != null && shouldRetryClaudeMaxTokens(
                code = response.code,
                body = errorBody,
            )
        ) {
            sentParams = params.copy(maxTokens = CLAUDE_RETRY_MAX_TOKENS)
            val retryBody = buildMessageRequest(providerSetting, sentMessages, sentParams, stream = false, keepThinkingLevel = keepThinkingLevel)
            response = client.newCall(messagesRequest(providerSetting, sentParams, key, retryBody)).await()
            errorBody = errorBodyOf(response)
        }
        // A replayed thinking block is bound to an earlier form of this conversation: once more
        // without the replayed thinking (see isClaudeThinkingBindingError).
        if (errorBody != null && isClaudeThinkingBindingError(response.code, errorBody)) {
            Log.w(TAG, "generateText: replayed thinking is bound to a different conversation; retrying without it")
            rememberRefusedThinking(sentMessages)
            keepThinkingLevel = true
            val strippedBody = buildMessageRequest(
                providerSetting, sentMessages.withoutReplayedThinking(), sentParams, stream = false, keepThinkingLevel = keepThinkingLevel,
            )
            response = client.newCall(messagesRequest(providerSetting, sentParams, key, strippedBody)).await()
            errorBody = errorBodyOf(response)
        }
        if (!response.isSuccessful) {
            keyRoulette.markFailedForHttpStatus(providerSetting.id.toString(), key, response.code)
            throw httpErrorFromResponse(
                response.code,
                errorBody.orEmpty(),
                response.headers,
            )
        }

        val bodyStr = me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.CHAT_BYTES)
        val bodyJson = json.parseToJsonElement(bodyStr).jsonObject

        // 从 JsonObject 中提取必要的信息
        val id = bodyJson["id"]?.jsonPrimitive?.contentOrNull ?: ""
        val model = bodyJson["model"]?.jsonPrimitive?.contentOrNull ?: ""
        val content = bodyJson["content"]?.jsonArray ?: JsonArray(emptyList())
        val stopReason = bodyJson["stop_reason"]?.jsonPrimitive?.contentOrNull ?: "unknown"
        // A refusal is a deterministic block: no in-place retry, failover may take it.
        me.rerere.ai.provider.stream.ContentBlockedException.fromFinishReason(stopReason)?.let { throw it }
        claudeInputTransformationsSummary(bodyJson["input_transformations"])?.let {
            Log.w(TAG, "generateText: input_transformations: $it")
        }
        val usage = parseClaudeUsage(bodyJson)

        return TextGenerationResult(
            id = id,
            model = model,
            message = parseMessage(content),
            finishReason = stopReason,
            usage = usage
        )
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): Flow<StreamChunk> = flow {
        var emittedAny = false
        var retriedMaxTokens = false
        var strippedThinking = false
        var retriedBinding = false
        // Whether the request that failed carried thinking.block_binding (set as each is built).
        val sentBinding = java.util.concurrent.atomic.AtomicBoolean(false)
        // Thinking refused earlier stays out (see refusedThinking).
        var sentMessages = withoutRefusedThinking(messages)
        var keepThinkingLevel = sentMessages !== messages
        var sentParams = params
        while (true) {
            try {
                streamClaudeWithPauseTurn(sentMessages, sentParams.model) { requestMessages ->
                    streamTextOnce(providerSetting, requestMessages, sentParams, keepThinkingLevel, sentBinding)
                }.collect { chunk ->
                    emittedAny = true
                    emit(chunk)
                }
                return@flow
            } catch (e: Exception) {
                // Both retries are safe only before any output was emitted (the 400 lands at
                // stream open), and each runs at most once.
                val detail = (e.message ?: "") + " " + (e.cause?.message ?: "")
                val code = (e as? HttpException)?.statusCode
                if (emittedAny || code == null) throw e
                when {
                    // Anthropic refused the binding field or its beta (see isClaudeBlockBindingRejection):
                    // once more without them, and none for this model from then on.
                    !retriedBinding && sentBinding.get() && isClaudeBlockBindingRejection(code, detail) -> {
                        retriedBinding = true
                        Log.w(TAG, "streamText: thinking.block_binding refused for ${sentParams.model.modelId}; retrying without it")
                        bindingRefused += bindingKey(providerSetting, sentParams.model.modelId)
                    }
                    // The non-stream path had this first; streaming is the default chat route,
                    // so the same one-shot max_tokens retry applies here.
                    !retriedMaxTokens && shouldRetryClaudeMaxTokens(code, detail) -> {
                        retriedMaxTokens = true
                        sentParams = sentParams.copy(maxTokens = CLAUDE_RETRY_MAX_TOKENS)
                    }
                    // A replayed thinking block is bound to an earlier form of this conversation
                    // (see isClaudeThinkingBindingError): once more without the replayed thinking.
                    !strippedThinking && isClaudeThinkingBindingError(code, detail) -> {
                        strippedThinking = true
                        Log.w(TAG, "streamText: replayed thinking is bound to a different conversation; retrying without it")
                        rememberRefusedThinking(sentMessages)
                        sentMessages = sentMessages.withoutReplayedThinking()
                        keepThinkingLevel = true
                    }
                    else -> throw e
                }
            }
        }
    }

    private fun streamTextOnce(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        keepThinkingLevel: Boolean,
        sentBinding: java.util.concurrent.atomic.AtomicBoolean,
    ): Flow<StreamChunk> = sseChunkFlow(client, TAG) {
        val requestBody = buildMessageRequest(providerSetting, messages, params, stream = true, keepThinkingLevel = keepThinkingLevel)
        sentBinding.set(requestBody.carriesClaudeBlockBinding())
        // Same key capture as generateTextOnce, for the stream's failure path.
        // Affinity: one conversation stays on one account.
        val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString(), params.sessionId)
        val request = messagesRequest(providerSetting, params, key, requestBody, stream = true)

        if (Logging.isDebugLoggingEnabled()) {
            Log.i(TAG, "streamText: ${json.encodeToString(redactSecrets(requestBody))}")

            requestBody["messages"]!!.jsonArray.forEach {
                Log.i(TAG, "streamText: ${redactSecrets(it)}")
            }
        }

        SseStream(
            request = request,
            decoder = ClaudeStreamDecoder(),
            // Park the exact key this stream used.
            onRejected = { code -> keyRoulette.markFailedForHttpStatus(providerSetting.id.toString(), key, code) },
        )
    }

    /** POST /messages with [body], and the `anthropic-beta` value the body needs (see [claudeBetaHeader]). */
    private fun messagesRequest(
        providerSetting: ProviderSetting.Claude,
        params: TextGenerationParams,
        key: String,
        body: JsonObject,
        stream: Boolean = false,
    ): Request = Request.Builder()
        .url("${providerSetting.baseUrl}/messages")
        .headers(params.customHeaders.toHeaders())
        .post(json.encodeToString(body).toRequestBody("application/json".toMediaType()))
        .addHeader("x-api-key", key)
        .addHeader("anthropic-version", ANTHROPIC_VERSION)
        .apply {
            if (stream) addHeader("Content-Type", "application/json")
            // Replaces any anthropic-beta from the custom headers with the merged value.
            claudeBetaHeader(params.customHeaders, body)?.let { header("anthropic-beta", it) }
        }
        .configureReferHeaders(providerSetting.baseUrl)
        .configureSessionHeaders(providerSetting.baseUrl, params.sessionId)
        .build()

    private fun buildMessageRequest(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        stream: Boolean = false
    ): JsonObject = buildMessageRequest(providerSetting, messages, params, stream, keepThinkingLevel = false)

    /**
     * [keepThinkingLevel]: thinking was left out of the history because Claude refused it as bound
     * to a different conversation. The tool turn then carries no thinking, but that is not a turn
     * from another provider: the request keeps the thinking it asked for (the API leaves out what it
     * cannot read instead of failing).
     */
    private fun buildMessageRequest(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        stream: Boolean,
        keepThinkingLevel: Boolean,
    ): JsonObject {
        return buildJsonObject {
            put("model", params.model.modelId)
            put(
                "messages",
                buildMessages(messages, providerSetting.promptCaching, providerSetting.promptCacheTtl)
            )
            // Derive the default output ceiling from the model's
            // context window instead of a flat 64k (which exceeded several models' real
            // output limit and triggered a 400 + the one-shot replay for every call). An
            // explicit params.maxTokens always wins; the 400 replay stays as the backstop.
            val caps = thinkingCapsFor(params.model.modelId)
            // A model added by hand can lack the mark. One that always thinks is asked for an effort
            // all the same: left out, it thinks at the deepest.
            val reasoningModel = params.model.abilities.contains(ModelAbility.REASONING) || caps?.thinkingField == false
            val requestedMaxTokens = params.maxTokens ?: claudeDefaultMaxTokens(params.model.contextLength)
            // A model that always thinks spends its thinking from max_tokens too: a small cap (a
            // title at 512) could be used up before any answer.
            val maxTokensSent = if (reasoningModel && caps?.off == ClaudeOff.OMIT_LOW_EFFORT) {
                requestedMaxTokens.coerceAtLeast(ALWAYS_THINKING_MIN_MAX_TOKENS)
            } else {
                requestedMaxTokens
            }
            put("max_tokens", maxTokensSent)

            // The tools and system breakpoints may live longer than the conversation's.
            val prefixCacheTtl = providerSetting.promptCacheTtl.prefixTtlFor(providerSetting.baseUrl)

            // 顶层 cache_control: 让 Anthropic 自动管理缓存断点
            if (providerSetting.promptCaching) {
                put("cache_control", cacheControlEphemeral(providerSetting.promptCacheTtl.apiValue))
            }

            // Sampling only where the model still takes it, and only with thinking off: the
            // newest models reject temperature/top_p outright, and with thinking on Anthropic
            // accepts neither a temperature nor a top_p below 0.95.
            val samplingAllowed = (caps?.samplingAllowed ?: true) &&
                (!reasoningModel || !params.reasoningLevel.isEnabled)
            if (samplingAllowed) {
                params.temperature?.let { put("temperature", it) }
                params.topP?.let { put("top_p", it) }
            }

            put("stream", stream)

            // system prompt
            // EVERY system message, not only the first: the loop's fallback system tail (memory,
            // the date, the Telegram addendum) was silently dropped on Claude. The cache
            // breakpoint stays on the first, stable system message so a changing tail never
            // invalidates the cached prefix.
            val systemMessages = messages.filter { it.role == MessageRole.SYSTEM }
            val stableSystemParts = systemMessages.firstOrNull()?.parts?.filterIsInstance<UIMessagePart.Text>().orEmpty()
            val systemTextParts = systemMessages.flatMap { it.parts.filterIsInstance<UIMessagePart.Text>() }
            if (systemTextParts.isNotEmpty()) {
                put("system", buildJsonArray {
                    systemTextParts.forEachIndexed { index, part ->
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", part.text)
                            if (providerSetting.promptCaching && index == stableSystemParts.lastIndex) {
                                put("cache_control", cacheControlEphemeral(prefixCacheTtl))
                            }
                        })
                    }
                })
            }

            // 处理 thinking
            // Two dialects: Anthropic's own API wants adaptive + output_config
            // (the classic enabled+budget_tokens shape is rejected on the newest models),
            // while every third-party Anthropic-compatible host (MiniMax, gateways) needs
            // the classic enabled+budget_tokens shape. The dialect is resolved per provider
            // (explicit override or host-derived, CLASSIC by default for unknown hosts).
            // A tool turn whose thinking Claude would reject (another provider's, or one cut off
            // before its signature) goes out with thinking off for this request, as Anthropic's
            // rules require; with thinking on, the request was refused with 400 every time.
            val thinkingLevel = if (!keepThinkingLevel && claudeToolTurnLacksThinking(messages)) ReasoningLevel.OFF else params.reasoningLevel
            if (reasoningModel) {
                when (resolveClaudeThinkingDialect(providerSetting, caps)) {
                    ClaudeThinkingDialect.ADAPTIVE -> {
                        // Below the minimum allowance thinking cannot run, so a small cap turns
                        // it off the way this model allows (the ceiling is the max_tokens
                        // actually sent, not only an explicit one).
                        val tooSmall = maxTokensSent - 1 < MIN_CLASSIC_THINKING_BUDGET
                        if (caps != null && !caps.thinkingField) {
                            val effort = when {
                                tooSmall || thinkingLevel == ReasoningLevel.OFF -> caps.efforts.first()
                                thinkingLevel == ReasoningLevel.AUTO -> "medium"
                                else -> clampClaudeEffort(thinkingLevel.effort, caps)
                            }
                            put("output_config", buildJsonObject { put("effort", effort) })
                        } else if (tooSmall || thinkingLevel == ReasoningLevel.OFF) {
                            when (caps?.off ?: ClaudeOff.DISABLED) {
                                // Thinking cannot be disabled here: the lowest effort instead.
                                ClaudeOff.OMIT_LOW_EFFORT -> put("output_config", buildJsonObject {
                                    put("effort", caps?.efforts?.firstOrNull() ?: "low")
                                })
                                ClaudeOff.BETWEEN_TOOLS -> put("thinking", buildJsonObject { put("type", "between_tools") })
                                ClaudeOff.DISABLED -> put("thinking", buildJsonObject { put("type", "disabled") })
                            }
                        } else if (thinkingLevel == ReasoningLevel.AUTO) {
                            put("thinking", buildJsonObject {
                                put("type", "adaptive")
                                put("display", "summarized")
                            })
                        } else {
                            put("thinking", buildJsonObject {
                                put("type", "adaptive")
                                put("display", "summarized")
                            })
                            put("output_config", buildJsonObject {
                                put("effort", clampClaudeEffort(thinkingLevel.effort, caps))
                            })
                        }
                    }

                    ClaudeThinkingDialect.CLASSIC -> {
                        when (thinkingLevel) {
                            ReasoningLevel.OFF -> {
                                put("thinking", buildJsonObject { put("type", "disabled") })
                            }

                            else -> {
                                // Anthropic-family hosts require budget_tokens >= 1024 and
                                // strictly below max_tokens; AUTO takes a middle default. The
                                // ceiling is the max_tokens actually sent: computing it from an
                                // explicit value only let a default-capped request carry a budget
                                // above its own max_tokens (a 400 and a wasted replay).
                                val ceiling = maxTokensSent - 1
                                if (ceiling < MIN_CLASSIC_THINKING_BUDGET) {
                                    put("thinking", buildJsonObject { put("type", "disabled") })
                                } else {
                                    val budget = when (thinkingLevel) {
                                        ReasoningLevel.AUTO -> 2_048
                                        else -> thinkingLevel.budgetTokens
                                    }.coerceIn(MIN_CLASSIC_THINKING_BUDGET, ceiling)
                                    put("thinking", buildJsonObject {
                                        put("type", "enabled")
                                        put("budget_tokens", budget)
                                    })
                                }
                            }
                        }
                    }
                }
            }

            // 处理工具
            val useFunctionTools =
                params.model.abilities.contains(ModelAbility.TOOL) && params.tools.isNotEmpty()
            val toolDefinitions = buildList {
                if (useFunctionTools) {
                    params.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            // Anthropic requires an object schema; a null
                            // parameters lambda emitted JSON null and 400s.
                            put("input_schema", json.encodeToJsonElement(
                                tool.parameters()
                                    ?: me.rerere.ai.core.InputSchema.Obj(
                                        properties = kotlinx.serialization.json.JsonObject(emptyMap())
                                    )
                            ))
                        })
                    }
                }
                params.model.tools.forEach { builtInTool ->
                    when (builtInTool) {
                        BuiltInTools.Search -> add(buildJsonObject {
                            put("type", "web_search_20250305")
                            put("name", "web_search")
                        })
                        BuiltInTools.UrlContext,
                        BuiltInTools.ImageGeneration,
                            -> Unit
                    }
                }
            }
            if (toolDefinitions.isNotEmpty()) {
                putJsonArray("tools") {
                    toolDefinitions.forEachIndexed { index, definition ->
                        if (providerSetting.promptCaching && index == toolDefinitions.lastIndex) {
                            add(JsonObject(
                                definition + mapOf(
                                    "cache_control" to cacheControlEphemeral(prefixCacheTtl)
                                )
                            ))
                        } else {
                            add(definition)
                        }
                    }
                }
            }
        }.mergeCustomBody(params.customBody)
            // After the custom body: the binding goes only where the final thinking is adaptive, and
            // not to a model Anthropic refused it for (see bindingRefused).
            .let { body ->
                if (bindingKey(providerSetting, params.model.modelId) in bindingRefused) {
                    body
                } else {
                    body.withClaudeBlockBinding(providerSetting.baseUrl, claudeCapsFor(params.model.modelId))
                }
            }
    }

    private fun cacheControlEphemeral(ttl: String?) = buildJsonObject {
        put("type", "ephemeral")
        ttl?.let { put("ttl", it) }
    }

    private fun buildMessages(
        messages: List<UIMessage>,
        promptCaching: Boolean,
        promptCacheTtl: ClaudePromptCacheTtl
    ) = buildJsonArray {
        messages
            .filter { it.isValidToUpload() && it.role != MessageRole.SYSTEM }
            .forEach { message ->
                if (message.role == MessageRole.ASSISTANT) {
                    addAssistantMessage(message)
                } else {
                    addUserMessage(message)
                }
            }
    }.let { messagesArray ->
        if (!promptCaching) return@let messagesArray
        insertMessagesCacheControl(messagesArray, promptCacheTtl)
    }

    /**
     * 在倒数第二条非 tool_result 的 user message 的最后一个 content block 上插入 cache_control
     */
    private fun insertMessagesCacheControl(
        messages: JsonArray,
        promptCacheTtl: ClaudePromptCacheTtl
    ): JsonArray {
        // 找出所有非 tool_result 的 user message 的索引
        val realUserIndices = messages.mapIndexedNotNull { index, msg ->
            val obj = msg.jsonObject
            if (obj["role"]?.jsonPrimitive?.contentOrNull == "user") {
                val content = obj["content"]?.jsonArray
                val isToolResult = content?.any {
                    it.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "tool_result"
                } == true
                if (!isToolResult) index else null
            } else null
        }

        // 取倒数第二条
        val targetIndex = if (realUserIndices.size >= 2) {
            realUserIndices[realUserIndices.size - 2]
        } else return messages

        // 在目标 message 的最后一个 content block 上添加 cache_control
        return JsonArray(messages.mapIndexed { index, msg ->
            if (index == targetIndex) {
                val obj = msg.jsonObject
                val content = obj["content"]?.jsonArray ?: return@mapIndexed msg
                val newContent = JsonArray(content.mapIndexed { contentIndex, block ->
                    if (contentIndex == content.lastIndex) {
                        JsonObject(
                            block.jsonObject + mapOf("cache_control" to cacheControlEphemeral(promptCacheTtl.apiValue))
                        )
                    } else block
                })
                JsonObject(obj + mapOf("content" to newContent))
            } else msg
        })
    }

    private fun JsonArrayBuilder.addAssistantMessage(message: UIMessage) {
        val groups = groupPartsByToolBoundary(message.parts)
        val contentBuffer = mutableListOf<JsonObject>()

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    group.parts.toContentBlocks().forEach { contentBuffer.add(it) }
                }

                is PartGroup.Tools -> {
                    // 添加 tool_use 到内容缓冲
                    group.tools.forEach { contentBuffer.add(it.toToolUseBlock()) }

                    // 输出 assistant 消息
                    add(buildJsonObject {
                        put("role", "assistant")
                        putJsonArray("content") { contentBuffer.forEach { add(it) } }
                    })
                    contentBuffer.clear()

                    // 紧跟 tool_result
                    add(buildJsonObject {
                        put("role", "user")
                        putJsonArray("content") {
                            group.tools.forEach { add(it.toToolResultBlock()) }
                        }
                    })
                }
            }
        }

        // 输出剩余内容
        if (contentBuffer.isNotEmpty()) {
            add(buildJsonObject {
                put("role", "assistant")
                putJsonArray("content") { contentBuffer.forEach { add(it) } }
            })
        }
    }

    private fun JsonArrayBuilder.addUserMessage(message: UIMessage) {
        // A turn carrying only parts Claude cannot represent
        // (audio/video) serialised as `"content": []`, which Anthropic rejects outright; the
        // conversation could then not continue until the attachment was deleted. Say what was
        // dropped instead of sending an empty turn.
        val blocks = message.parts.flatMap { it.toContentBlocks() }
        add(buildJsonObject {
            put("role", message.role.name.lowercase())
            putJsonArray("content") {
                if (blocks.isEmpty()) {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", UNSUPPORTED_ATTACHMENT_PLACEHOLDER)
                    })
                } else {
                    blocks.forEach { add(it) }
                }
            }
        })
    }

    private fun UIMessagePart.toContentBlocks(): List<JsonObject> = when (this) {
        is UIMessagePart.ServerTool -> serverToolContentBlocks()
        else -> listOfNotNull(toContentBlock())
    }

    /**
     * 解析后 server tool 的 call/result 会合并到同一个 part。回放连续 server tool 时
     * 按原始 content block index 还原顺序；旧消息没有 index 时回退为先 calls、后 results。
     */
    private fun List<UIMessagePart>.toContentBlocks(): List<JsonObject> = buildList {
        val serverTools = mutableListOf<UIMessagePart.ServerTool>()

        fun flushServerTools() {
            val calls = mutableListOf<Pair<JsonObject, Int?>>()
            val results = mutableListOf<Pair<JsonObject, Int?>>()
            serverTools.forEach { tool ->
                val blocks = tool.serverToolContentBlocks()
                val metadata = tool.metadataAs<ServerToolMetadata>()
                blocks.firstOrNull()?.let { calls.add(it to metadata?.callIndex) }
                blocks.getOrNull(1)?.let { results.add(it to metadata?.resultIndex) }
            }
            val blocks = calls + results
            val orderedBlocks = if (blocks.all { it.second != null }) {
                blocks.sortedBy { it.second }
            } else {
                blocks
            }
            orderedBlocks.forEach { add(it.first) }
            serverTools.clear()
        }

        for (part in this@toContentBlocks) {
            if (part is UIMessagePart.ServerTool) {
                serverTools.add(part)
            } else {
                flushServerTools()
                addAll(part.toContentBlocks())
            }
        }
        flushServerTools()
    }

    private fun UIMessagePart.ServerTool.serverToolContentBlocks(): List<JsonObject> {
        val metadata = metadataAs<ServerToolMetadata>()
        val protocol = metadata?.protocol
        if (protocol != null && protocol != ServerToolProtocol.ANTHROPIC_MESSAGES) return emptyList()

        return buildList {
            val rawCall = metadata?.call.takeIf { protocol == ServerToolProtocol.ANTHROPIC_MESSAGES }
            add(rawCall?.let {
                if (input == null) it else JsonObject(it + mapOf("input" to input))
            } ?: buildJsonObject {
                    put("type", "server_tool_use")
                    put("id", toolCallId)
                    put("name", toolName)
                    input?.let { put("input", it) }
                })
            val rawResult = metadata?.result.takeIf { protocol == ServerToolProtocol.ANTHROPIC_MESSAGES }
            if (isFinished && (output != null || rawResult != null)) {
                add(rawResult ?: buildJsonObject {
                    put("type", "${toolName}_tool_result")
                    put("tool_use_id", toolCallId)
                    output?.let { put("content", it) }
                })
            }
        }
    }

    private fun UIMessagePart.toContentBlock(): JsonObject? = when (this) {
        is UIMessagePart.Text -> buildJsonObject {
            put("type", "text")
            put("text", text)
        }

        is UIMessagePart.Image -> buildJsonObject {
            // A web image goes by URL: the base64 branch used to send the URL text as if it
            // were image data.
            if (url.startsWith("http://") || url.startsWith("https://")) {
                put("type", "image")
                put("source", buildJsonObject {
                    put("type", "url")
                    put("url", url)
                })
                return@buildJsonObject
            }
            encodeBase64(withPrefix = false).onSuccess { encoded ->
                put("type", "image")
                put("source", buildJsonObject {
                    put("type", "base64")
                    put("media_type", encoded.mimeType)
                    put("data", encoded.base64)
                })
            }.onFailure {
                Log.w(TAG, "encode image failed: $url", it)
                put("type", "text")
                put("text", me.rerere.ai.util.IMAGE_UNREADABLE_PLACEHOLDER)
            }
        }

        is UIMessagePart.Reasoning -> {
            val claudeMeta = metadataAs<ClaudeReasoningMetadata>()
            when {
                // Redacted thinking replays verbatim: no `thinking` text exists for it.
                claudeMeta?.redactedData != null -> buildJsonObject {
                    put("type", "redacted_thinking")
                    put("data", claudeMeta.redactedData)
                }
                !claudeMeta?.signature.isNullOrBlank() -> buildJsonObject {
                    put("type", "thinking")
                    put("thinking", reasoning)
                    put("signature", claudeMeta!!.signature!!)
                }
                // No signature: thinking another provider produced, or Claude thinking cut off
                // by Stop before its signature arrived (content_block_start carries ""). Claude
                // rejects such a block with 400 "invalid signature" on EVERY later request, which
                // left the chat permanently broken; the block is left out instead.
                else -> null
            }
        }

        else -> null
    }

    private fun UIMessagePart.Tool.toToolUseBlock() = buildJsonObject {
        put("type", "tool_use")
        put("id", claudeToolId(toolCallId))
        put("name", toolName)
        // Arguments that are not JSON go out as an honest marker, not a made-up `{}`.
        put("input", wireArgumentsJson())
    }

    private fun UIMessagePart.Tool.toToolResultBlock() = buildJsonObject {
        put("type", "tool_result")
        put("tool_use_id", claudeToolId(toolCallId))
        putJsonArray("content") {
            output.mapNotNull { it.toContentBlock() }.forEach { add(it) }
        }
        // A call that failed, was refused or was blocked: Claude reads the flag to retry or
        // change approach.
        if (resultIsError) put("is_error", true)
    }

    internal fun parseMessage(content: JsonArray): UIMessage {
        val parts = mutableListOf<UIMessagePart>()
        val serverToolIndexes = mutableMapOf<String, Int>()

        content.forEachIndexed { blockIndex, contentBlock ->
            val block = contentBlock.jsonObject
            val type = block["type"]?.jsonPrimitive?.contentOrNull

            when (type) {
                "text", "text_delta" -> {
                    val text = block["text"]?.jsonPrimitive?.contentOrNull ?: ""
                    if (text.isNotEmpty()) {
                        parts.add(UIMessagePart.Text(text))
                    }
                }

                "thinking", "thinking_delta", "signature_delta" -> {
                    val thinking = block["thinking"]?.jsonPrimitive?.contentOrNull ?: ""
                    val signature = block["signature"]?.jsonPrimitive?.contentOrNull
                    if (thinking.isNotEmpty() || signature != null) {
                        val reasoning = UIMessagePart.Reasoning(
                            reasoning = thinking,
                            createdAt = Clock.System.now(),
                            finishedAt = null
                        )
                        if (signature != null) {
                            reasoning.metadata = ClaudeReasoningMetadata(signature = signature).toMetadata()
                        }
                        parts.add(reasoning)
                    }
                }

                "redacted_thinking" -> {
                    val data = block["data"]?.jsonPrimitiveOrNull?.contentOrNull
                    if (data != null) {
                        // Preserve the payload for verbatim replay instead of printing it
                        // to logcat and dropping the block (which 400s the next tool turn
                        // under extended thinking).
                        val reasoning = UIMessagePart.Reasoning(
                            reasoning = "",
                            createdAt = Clock.System.now(),
                            finishedAt = null
                        )
                        reasoning.metadata = ClaudeReasoningMetadata(redactedData = data).toMetadata()
                        parts.add(reasoning)
                    }
                }

                "tool_use" -> {
                    val id = block["id"]?.jsonPrimitive?.contentOrNull ?: ""
                    val name = block["name"]?.jsonPrimitive?.contentOrNull ?: ""
                    val input = block["input"]?.jsonObject ?: JsonObject(emptyMap())
                    parts.add(
                        UIMessagePart.Tool(
                            toolCallId = id,
                            toolName = name,
                            input = if (input.isEmpty()) "" else json.encodeToString(input),
                            output = emptyList()
                        )
                    )
                }

                else -> if (type.isClaudeServerToolUseType()) {
                    val id = block["id"]?.jsonPrimitive?.contentOrNull ?: ""
                    serverToolIndexes[id] = parts.size
                    parts.add(
                        UIMessagePart.ServerTool(
                            toolCallId = id,
                            toolName = block["name"]?.jsonPrimitive?.contentOrNull ?: "",
                            input = block["input"],
                            status = ServerToolStatus.IN_PROGRESS,
                            metadata = ServerToolMetadata(
                                protocol = ServerToolProtocol.ANTHROPIC_MESSAGES,
                                call = block,
                                callIndex = blockIndex,
                            ).toMetadata(),
                        )
                    )
                } else if (type == "input_json_delta") {
                    val input = block["partial_json"]?.jsonPrimitive?.contentOrNull
                    parts.add(
                        UIMessagePart.Tool(
                            toolCallId = "",
                            toolName = "",
                            input = input ?: "",
                            output = emptyList()
                        )
                    )
                } else if (type.isClaudeServerToolResultType()) {
                    val id = block["tool_use_id"]?.jsonPrimitive?.contentOrNull ?: ""
                    val output = block["content"]
                    val status = if (output.isClaudeServerToolError()) {
                        ServerToolStatus.FAILED
                    } else {
                        ServerToolStatus.COMPLETED
                    }
                    val index = serverToolIndexes[id]
                    if (index == null || parts.getOrNull(index) !is UIMessagePart.ServerTool) {
                        parts.add(UIMessagePart.ServerTool(
                            toolCallId = id,
                            toolName = type?.removeSuffix("_tool_result") ?: "",
                            output = output,
                            status = status,
                            metadata = ServerToolMetadata(
                                protocol = ServerToolProtocol.ANTHROPIC_MESSAGES,
                                result = block,
                                resultIndex = blockIndex,
                            ).toMetadata(),
                        ))
                    } else {
                        val tool = parts[index] as UIMessagePart.ServerTool
                        parts[index] = tool.copy(
                            output = output,
                            status = status,
                            metadata = ServerToolMetadata(
                                protocol = ServerToolProtocol.ANTHROPIC_MESSAGES,
                                call = tool.metadataAs<ServerToolMetadata>()?.call,
                                callIndex = tool.metadataAs<ServerToolMetadata>()?.callIndex,
                                result = block,
                                resultIndex = blockIndex,
                            ).toMetadata(),
                        )
                    }
                }
            }
        }

        return UIMessage(
            role = MessageRole.ASSISTANT,
            parts = parts
        )
    }
}

/** The least max_tokens a model that always thinks is sent, so a short answer still has room. */
internal const val ALWAYS_THINKING_MIN_MAX_TOKENS = 4_096

/** The conservative ceiling the one-shot max_tokens retry uses. */
internal const val CLAUDE_RETRY_MAX_TOKENS = 8_192

/** floor/ceiling for the context-derived default output limit. */
internal const val CLAUDE_MIN_DEFAULT_MAX_TOKENS = 1_024
internal const val CLAUDE_MAX_DEFAULT_MAX_TOKENS = 64_000

/**
 * The request default when the user did not choose a max_tokens.
 * A flat 64k is greater than many Claude-compatible models' real output ceiling, so every
 * call was rejected with a 400 and replayed at 8k (doubling latency and cost). Deriving the
 * ceiling from the model's context window (a quarter of it, clamped) matches the published
 * model families closely enough that the 400 replay becomes a genuine anomaly, not the norm.
 * Unknown context keeps a conservative 16k default.
 */
internal fun claudeDefaultMaxTokens(contextLength: Int?): Int {
    if (contextLength == null || contextLength <= 0) return 16_000
    return (contextLength / 4).coerceIn(CLAUDE_MIN_DEFAULT_MAX_TOKENS, CLAUDE_MAX_DEFAULT_MAX_TOKENS)
}

/**
 * True when a rejected Claude request should be retried once with a lower
 * max_tokens: a 400 whose body names max_tokens (Anthropic-compatible backends with lower
 * output ceilings reject the 64k default this way). Pure - unit-tested.
 */
internal fun shouldRetryClaudeMaxTokens(code: Int, body: String): Boolean =
    code == 400 && body.contains("max_tokens", ignoreCase = true)

internal fun String?.isClaudeServerToolResultType(): Boolean =
    this != null && this != "tool_result" && endsWith("_tool_result")

internal fun String?.isClaudeServerToolUseType(): Boolean =
    this == "server_tool_use" || (this != null && this != "tool_use" && endsWith("_tool_use"))

internal fun JsonElement?.isClaudeServerToolError(): Boolean {
    val content = this as? JsonObject ?: return false
    return content["type"]?.jsonPrimitive?.contentOrNull?.endsWith("_error") == true
}

/** The TTL for the tools and system breakpoints (see [ClaudePromptCacheTtl.MIXED]). */
internal fun ClaudePromptCacheTtl.prefixTtlFor(baseUrl: String): String? = when (this) {
    ClaudePromptCacheTtl.MIXED -> if (baseUrl.contains("://api.anthropic.com")) "1h" else null
    else -> apiValue
}

/**
 * True when the request ends in this turn's tool loop and that assistant message calls a tool but
 * carries no thinking block Claude accepts (signed or redacted). With thinking on, Claude refuses
 * it ("a final assistant message must start with a thinking block"). It happens after a mid-turn
 * failover from another provider, or a Stop that cut a signature off.
 */
internal fun claudeToolTurnLacksThinking(messages: List<UIMessage>): Boolean {
    val last = messages.lastOrNull { it.role != MessageRole.SYSTEM } ?: return false
    if (last.role != MessageRole.ASSISTANT) return false
    val parts = last.parts
    val lastTool = parts.indexOfLast { it is UIMessagePart.Tool }
    // Only mid-loop: the reply ends in this step's tool calls.
    if (lastTool < 0 || lastTool != parts.lastIndex) return false
    // One reply holds every step; the final wire assistant message is this step's segment, from
    // after the previous step's tool calls up to this step's (see addAssistantMessage).
    var runStart = lastTool
    while (runStart > 0 && parts[runStart - 1] is UIMessagePart.Tool) runStart--
    val segmentStart = parts.subList(0, runStart).indexOfLast { it is UIMessagePart.Tool } + 1
    return parts.subList(segmentStart, runStart).none { part ->
        part is UIMessagePart.Reasoning && part.metadataAs<ClaudeReasoningMetadata>().let { meta ->
            meta?.redactedData != null || !meta?.signature.isNullOrBlank()
        }
    }
}

/**
 * Claude accepts tool ids matching `^[a-zA-Z0-9_-]+$`. Ids from other providers (OpenAI-style
 * hosts made ids like `resp:tool-0`) made every request after a model switch fail. The mapping is
 * deterministic, so a tool_use and its tool_result keep matching ids.
 */
internal fun claudeToolId(id: String): String {
    if (id.isNotEmpty() && id.length <= 64 && id.all { it.isLetterOrDigit() && it.code < 128 || it == '_' || it == '-' }) {
        return id
    }
    val cleaned = id.map { if (it.isLetterOrDigit() && it.code < 128 || it == '_' || it == '-') it else '_' }
        .joinToString("").take(48)
    val hash = Integer.toHexString(id.hashCode())
    return "${cleaned}_$hash".trimStart('_').ifEmpty { "tool_$hash" }
}

/** The beta that lets a request set `thinking.block_binding` (without it the field is a 400). */
internal const val CLAUDE_THINKING_BINDING_BETA = "thinking-binding-controls-2026-08-01"

/** Anthropic's own API. Gateways, proxies and other Anthropic-shaped hosts do not take the binding field. */
internal fun isAnthropicFirstParty(baseUrl: String): Boolean =
    baseUrl.toHttpUrlOrNull()?.host.equals("api.anthropic.com", ignoreCase = true)

/**
 * [this] request body with `thinking.block_binding.prefix_mismatch_behavior: "drop_block"` on
 * Anthropic's own API when the request thinks adaptively: a replayed thinking block whose
 * conversation changed since it was written is then dropped and the request goes on, instead of
 * failing with a 400. The API takes the field only with `{type: "adaptive"}` (any other type,
 * Sonnet 5.5's between_tools included, is a 400), so nothing else gets it. A model that always
 * thinks runs adaptive when `thinking` is left out, so there it is sent as adaptive explicitly.
 */
internal fun JsonObject.withClaudeBlockBinding(baseUrl: String, caps: ClaudeCaps?): JsonObject {
    if (!isAnthropicFirstParty(baseUrl)) return this
    val adaptive = when (val thinking = this["thinking"]) {
        null -> if (caps?.off == ClaudeOff.OMIT_LOW_EFFORT) buildJsonObject { put("type", "adaptive") } else return this
        is JsonObject -> thinking.takeIf { (it["type"] as? JsonPrimitive)?.contentOrNull == "adaptive" } ?: return this
        else -> return this
    }
    val binding = buildJsonObject { put("prefix_mismatch_behavior", "drop_block") }
    return JsonObject(this + ("thinking" to JsonObject(adaptive + ("block_binding" to binding))))
}

/**
 * The `anthropic-beta` value for a request with [body]: the betas the custom headers name, plus
 * [CLAUDE_THINKING_BINDING_BETA] when the body sets `block_binding`. Null when the body needs no
 * beta of its own (the custom headers then go out as they are).
 */
internal fun claudeBetaHeader(customHeaders: List<CustomHeader>, body: JsonObject): String? {
    if (!body.carriesClaudeBlockBinding()) return null
    val named = customHeaders
        .filter { it.name.trim().equals("anthropic-beta", ignoreCase = true) }
        .flatMap { it.value.split(',') }
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    return (named + CLAUDE_THINKING_BINDING_BETA).distinct().joinToString(",")
}

/**
 * Anthropic's 400 for a replayed thinking block whose conversation (system, tools or an earlier
 * message) changed since the block was written: "Invalid `signature` in `thinking` block. The
 * block is bound to a different conversation. ...". Matched on that phrase. Any Claude-protocol
 * host can return it; the cure is to send the history again without the replayed thinking.
 */
internal fun isClaudeThinkingBindingError(code: Int, body: String): Boolean =
    code == 400 && body.contains("bound to a different conversation", ignoreCase = true)

/** The request [this] sets `thinking.block_binding` (and so goes with its beta, see [claudeBetaHeader]). */
internal fun JsonObject.carriesClaudeBlockBinding(): Boolean = (this["thinking"] as? JsonObject)?.get("block_binding") != null

/**
 * Anthropic's 400 refusing `thinking.block_binding` or its beta, as an account, model or endpoint
 * without them answers: the error names the field (sent without the beta it is "...block_binding:
 * Extra inputs are not permitted") or the beta, or says the `anthropic-beta` header carries a value
 * that is unknown, unexpected, unsupported or not allowed. Never the binding check itself (see
 * [isClaudeThinkingBindingError], whose message names the field too). A 400 about anything else is
 * not this.
 */
internal fun isClaudeBlockBindingRejection(code: Int, body: String): Boolean {
    if (code != 400 || isClaudeThinkingBindingError(code, body)) return false
    if (body.contains("block_binding", ignoreCase = true) || body.contains("thinking-binding-controls", ignoreCase = true)) return true
    return body.contains("anthropic-beta", ignoreCase = true) && BETA_REFUSAL_WORDS.any { body.contains(it, ignoreCase = true) }
}

private val BETA_REFUSAL_WORDS = listOf("unexpected", "unknown", "unsupported", "not supported", "not allowed", "not permitted", "invalid")

/** How many refused thinking blocks a provider remembers (see ClaudeProvider.refusedThinking). */
private const val MAX_REFUSED_THINKING = 2_000

/** The key a replayed Claude thinking part is remembered by: a hash of its signature or redacted data. */
internal fun UIMessagePart.Reasoning.claudeThinkingKey(): String? {
    val meta = metadataAs<ClaudeReasoningMetadata>() ?: return null
    val raw = meta.signature?.takeIf { it.isNotBlank() } ?: meta.redactedData ?: return null
    return sha256Hex(raw)
}

/** [this] without the thinking parts whose [claudeThinkingKey] is in [keys]. */
internal fun List<UIMessage>.withoutThinking(keys: Set<String>): List<UIMessage> {
    if (keys.isEmpty()) return this
    var changed = false
    val out = map { message ->
        if (message.role != MessageRole.ASSISTANT) return@map message
        val kept = message.parts.filterNot { it is UIMessagePart.Reasoning && it.claudeThinkingKey() in keys }
        if (kept.size == message.parts.size) {
            message
        } else {
            changed = true
            message.copy(parts = kept)
        }
    }
    return if (changed) out else this
}

/** [this] with no thinking in the assistant turns it replays (signed, redacted or other). */
internal fun List<UIMessage>.withoutReplayedThinking(): List<UIMessage> = map { message ->
    if (message.role != MessageRole.ASSISTANT || message.parts.none { it is UIMessagePart.Reasoning }) {
        message
    } else {
        message.copy(parts = message.parts.filterNot { it is UIMessagePart.Reasoning })
    }
}

/**
 * A one-line count of a response's `input_transformations` (thinking the API dropped or let
 * through after the binding check) by type and reason, e.g.
 * "thinking_dropped/prefix_binding_mismatch=2"; null when there are none.
 */
internal fun claudeInputTransformationsSummary(transformations: JsonElement?): String? {
    val entries = (transformations as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
    if (entries.isEmpty()) return null
    return entries.groupingBy { entry ->
        val type = (entry["type"] as? JsonPrimitive)?.contentOrNull ?: "unknown"
        val reason = (entry["reason"] as? JsonPrimitive)?.contentOrNull
        if (reason == null) type else "$type/$reason"
    }.eachCount().entries.joinToString(", ") { (key, count) -> "$key=$count" }
}

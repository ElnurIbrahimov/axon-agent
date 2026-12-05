package me.rerere.ai.provider.providers.openai

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.stream.requireBounded
import me.rerere.ai.provider.stream.StreamClosedBeforeTerminalException
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.provider.stream.StreamLiveness
import me.rerere.ai.provider.stream.launchByteHeartbeats
import me.rerere.ai.provider.stream.withByteLiveness
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.OpenRouterReasoningMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.markFailedForHttpStatus
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.configureSessionHeaders
import me.rerere.ai.util.encodeBase64
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.httpErrorFromResponse
import me.rerere.ai.util.parseErrorDetail
import me.rerere.ai.util.openAiPromptCacheKey
import me.rerere.ai.util.withRetryAfter
import me.rerere.ai.util.redactSecrets
import me.rerere.ai.util.toHeaders
import me.rerere.common.android.Logging
import me.rerere.common.http.await
import me.rerere.common.http.jsonArrayOrNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonPrimitiveOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import kotlin.time.Clock

private const val TAG = "ChatCompletionsAPI"

// Same wording toToolResultContent() already uses when downgrading a tool-result image to
// text for a model without image input support; reused here for consistency.
private const val IMAGE_UNSUPPORTED_PLACEHOLDER =
    "[Image output omitted: current model does not support image input]"

/**
 * How long a stream that sent its finish reason may stay quiet before it is completed: some
 * gateways send the last chunk and hold the socket open. Tests shorten it.
 */
internal var FINISH_GRACE_MS = 5_000L

/** The Chat Completions surface cannot carry audio or video. */
private const val ATTACHMENT_UNSUPPORTED_PLACEHOLDER =
    "[audio/video attachment omitted: this provider cannot read it]"

class ChatCompletionsAPI(
    private val client: OkHttpClient,
    private val keyRoulette: KeyRoulette
) : OpenAIImpl {
    override suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult = withContext(Dispatchers.IO) {
        val requestBody =
            buildChatCompletionRequest(
                messages = messages,
                params = params,
                providerSetting = providerSetting
            )

        // Phase 11.4 - sessionId is the conversation id: pass it as the key-affinity
        // token so one conversation stays on one account and its prompt cache hits.
        // Captured so a failure can park this exact key.
        val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString(), params.sessionId)
        val request = Request.Builder()
            .url("${providerSetting.baseUrl}${providerSetting.chatCompletionsPath}")
            .headers(params.customHeaders.toHeaders())
            .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
            .addHeader("Authorization", "Bearer $key")
            .configureReferHeaders(providerSetting.baseUrl)
            .configureSessionHeaders(providerSetting.baseUrl, params.sessionId)
            .build()

        if (Logging.isDebugLoggingEnabled()) {
            Log.i(TAG, "generateText: ${json.encodeToString(redactSecrets(requestBody))}")
        }

        val response = client.newCall(request).await()
        if (!response.isSuccessful) {
            // 401/402/403/429 park this key so retries rotate off it.
            keyRoulette.markFailedForHttpStatus(providerSetting.id.toString(), key, response.code)
            throw httpErrorFromResponse(response.code, me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.ERROR_BYTES), response.headers)
        }

        val bodyStr = me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.CHAT_BYTES)
        val bodyJson = json.parseToJsonElement(bodyStr).jsonObject

        // Some gateways answer 200 with an error envelope; surface the
        // server's own message instead of the opaque "choices is null".
        (bodyJson["error"] as? JsonObject)?.let { throw it.parseErrorDetail() }

        // 从 JsonObject 中提取必要的信息
        val id = bodyJson["id"]?.jsonPrimitive?.contentOrNull ?: ""
        val model = bodyJson["model"]?.jsonPrimitive?.contentOrNull ?: ""
        val choice = bodyJson["choices"]?.jsonArray?.get(0)?.jsonObject ?: error("choices is null")

        val message = choice["message"]?.jsonObject ?: throw Exception("message is null")
        val finishReason = choice["finish_reason"]
            ?.jsonPrimitive
            ?.content
            ?: "unknown"
        val usage = parseTokenUsage(bodyJson["usage"] as? JsonObject)
        val parsed = parseMessage(message)

        TextGenerationResult(
            id = id,
            model = model,
            message = parsed,
            finishReason = dsmlAwareFinishReason(finishReason, parsed),
            usage = usage
        )
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = callbackFlow {
        val requestBody = buildChatCompletionRequest(
            messages = messages,
            params = params,
            providerSetting = providerSetting,
            stream = true,
        )

        // Captured so a failure can park this exact key.
        val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString(), params.sessionId)
        val request = Request.Builder()
            .url("${providerSetting.baseUrl}${providerSetting.chatCompletionsPath}")
            .headers(params.customHeaders.toHeaders())
            .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
            .addHeader("Authorization", "Bearer $key")
            .addHeader("Content-Type", "application/json")
            .configureReferHeaders(providerSetting.baseUrl)
            .configureSessionHeaders(providerSetting.baseUrl, params.sessionId)
            .build()

        if (Logging.isDebugLoggingEnabled()) {
            Log.i(TAG, "streamText: ${json.encodeToString(redactSecrets(requestBody))}")
        }

        // just for debugging response body
        // Body reads go through readCappedString (see HttpBodyLimit).

        val decoder = ChatCompletionsStreamDecoder()

        fun sendChunks(chunks: Iterable<StreamChunk>) {
            chunks.forEach { chunk ->
                trySend(chunk).onFailure { e ->
                    Log.w(TAG, "onEvent: chunk dropped (${e?.message})")
                }
            }
        }

        // Guarded by the decoder's lock, as every decoder call is: okhttp's callbacks and the
        // finish grace run on different threads.
        var finishGrace: Job? = null
        var streamEnded = false

        /**
         * Once a finish reason arrived, completes the stream [FINISH_GRACE_MS] after the last event
         * (a gateway can send the last chunk and hold the socket open). A later event that carries
         * something, such as the usage chunk, starts the wait again; an empty keep-alive (decoded to
         * a heartbeat) does not, and a later chunk that blanks the finish reason stops it. The
         * decoder still fails a DeepSeek interruption.
         */
        fun restartFinishGrace(eventSource: EventSource, chunks: List<StreamChunk>) = synchronized(decoder) {
            if (streamEnded) return@synchronized
            if (!decoder.sawFinishReason) {
                finishGrace?.cancel()
                finishGrace = null
                return@synchronized
            }
            if (finishGrace != null && chunks.all { it is StreamChunk.Heartbeat }) return@synchronized
            finishGrace?.cancel()
            finishGrace = launch {
                delay(FINISH_GRACE_MS)
                // The flow is closed before the lock is let go (on every path that finishes the
                // decoder): otherwise another path could take it, find the decoder finished and
                // close the flow as a success ahead of a DeepSeek interruption thrown here.
                synchronized(decoder) {
                    if (!isActive) return@launch
                    try {
                        sendChunks(decoder.onClosed())
                        close()
                    } catch (e: Throwable) {
                        Log.w(TAG, "Stream ended with a failure", e)
                        close(e)
                    }
                }
                eventSource.cancel()
            }
        }

        val listener = object : EventSourceListener() {
            override fun onEvent(
                eventSource: EventSource,
                id: String?,
                type: String?,
                data: String
            ) {
                if (Logging.isDebugLoggingEnabled()) {
                    Log.d(TAG, "onEvent: $data")
                }
                synchronized(decoder) {
                    try {
                        val result = decoder.accept(SseEvent(id = id, event = type, data = data).requireBounded())
                        sendChunks(result.chunks)
                        if (result.completed) close() else restartFinishGrace(eventSource, result.chunks)
                    } catch (e: HttpException) {
                        close(e)
                    } catch (e: IllegalStateException) {
                        // A decoder-raised protocol desync (IllegalStateException)
                        // terminates the stream; only genuinely unparseable single lines may be
                        // skipped (mirrors GoogleProvider's branch). Skipping desyncs silently
                        // dropped deltas while the reply still counted as successful.
                        Log.e(TAG, "Stream terminated", e)
                        close(e)
                    } catch (e: SerializationException) {
                        // The salvage branch is for one undecodable line only.
                        // Everything else is a protocol failure and closes the stream below:
                        // the old Throwable branch swallowed decoder bugs (a role outside the
                        // enum, a non-object reasoning_details element, a non-image Gemini
                        // inlineData part) and let the turn finish as a truncated "success".
                        Log.w(TAG, "onEvent: skipping undecodable chunk (${e.message})", e)
                    } catch (e: Throwable) {
                        Log.e(TAG, "Stream terminated", e)
                        close(e)
                    }
                }
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                var exception = t

                Log.w(TAG, "onFailure: ${t?.javaClass?.name} ${t?.message} / $response", t)

                if (response != null && !response.isSuccessful) {
                    // 401/402/403/429 park this key so the next attempt
                    // (including the retry path, which keeps the same sessionId) rotates.
                    keyRoulette.markFailedForHttpStatus(providerSetting.id.toString(), key, response.code)
                }

                // A stripped (EventSource-owned) response is expected
                // here; the guarded read degrades to "" instead of crashing the process.
                val bodyRaw = me.rerere.ai.util.HttpBodyLimit.readCappedStringOrEmpty(response, me.rerere.ai.util.HttpBodyLimit.ERROR_BYTES)
                try {
                    if (!bodyRaw.isNullOrBlank()) {
                        val bodyElement = Json.parseToJsonElement(bodyRaw)
                        if (Logging.isDebugLoggingEnabled()) {
                            Log.d(TAG, "onFailure: error body $bodyElement")
                        }
                        exception = bodyElement.parseErrorDetail(response?.code)
                            .withRetryAfter(response?.headers, bodyRaw)
                        if (me.rerere.common.android.Logging.isDebugLoggingEnabled()) {
                            Log.i(TAG, "onFailure: $exception")
                        }
                    } else if (response != null && !response.isSuccessful) {
                        // An HTTP failure with an empty body must still carry its status; a
                        // null exception would close the flow as a NORMAL completion and
                        // mask the error from the retry guards.
                        exception = HttpException("Failed to get response: ${response.code}", response.code)
                            .withRetryAfter(response.headers, null)
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "onFailure: failed to parse from $bodyRaw", e)
                    exception = if (response != null && !response.isSuccessful) {
                        httpErrorFromResponse(response.code, bodyRaw.orEmpty(), response.headers)
                    } else {
                        e
                    }
                } finally {
                    // Full-protocol round - a null cause (t and response both null) used to
                    // close the flow as a NORMAL completion: no Finish, no error, and the
                    // retry guards never saw a failure. Synthesize one, like ResponseAPI
                    // and GoogleProvider already do.
                    close(exception ?: java.io.IOException("Stream failed without a cause"))
                }
            }

            override fun onClosed(eventSource: EventSource) {
                synchronized(decoder) {
                    if (decoder.sawTerminalMarker) {
                        // The decoder fails the attempt here too (a provider interruption, a cut
                        // tool call); that must close the flow with the failure, not escape okhttp.
                        try {
                            sendChunks(decoder.onClosed())
                            close()
                        } catch (e: Throwable) {
                            Log.w(TAG, "Stream ended with a failure", e)
                            close(e)
                        }
                    } else {
                        // A clean close without the provider's terminal marker is
                        // a truncated reply, not success (mirrors the Responses transport).
                        close(StreamClosedBeforeTerminalException())
                    }
                }
            }
        }

        // Keep-alive comments never reach the listener; their bytes still prove the host is alive.
        val liveness = StreamLiveness()
        val beats = launchByteHeartbeats(liveness)
        val eventSource = EventSources.createFactory(client.withByteLiveness(liveness)).newEventSource(request, listener)

        awaitClose {
            synchronized(decoder) {
                streamEnded = true
                finishGrace?.cancel()
            }
            beats.cancel()
            eventSource.cancel()
        }
        // trySend 在缓冲满时会静默丢弃 delta，导致回复中间缺字 (#1295)，因此缓冲必须无界
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

    private fun buildChatCompletionRequest(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        providerSetting: ProviderSetting.OpenAI,
        stream: Boolean = false,
    ): JsonObject {
        val host = providerSetting.baseUrl.toHttpUrl().host
        val isOpenRouter = host == "openrouter.ai"
        // OpenRouter prompt caching: add per-block cache_control breakpoints for every model.
        // Anthropic/Gemini/Qwen need them explicitly; providers that cache automatically
        // (OpenAI/DeepSeek/Grok/MiniMax) have the field stripped by OpenRouter. So this is safe
        // for any model and, unlike top-level cache_control, never pins routing to one upstream.
        val openRouterCache = isOpenRouter && providerSetting.promptCaching
        // DeepSeek rejects a tool-calling request whose assistant turns
        // dropped their reasoning_content (400), so the user-facing "include history reasoning"
        // switch cannot be honoured verbatim when tools are in play. Honour the API's requirement
        // instead of sending a request we know will be refused.
        val mustReplayReasoning = shouldReplayReasoning(
            configured = providerSetting.includeHistoryReasoning,
            host = host,
            hasTools = params.tools.isNotEmpty(),
        )
        val messagesArray = buildMessages(
            messages = messages,
            includeHistoryReasoning = mustReplayReasoning,
            openRouterCache = openRouterCache,
            includeOpenRouterReasoningDetails = isOpenRouter,
            supportInputModalities = params.model.inputModalities,
        ).let {
            if (openRouterCache) insertOpenRouterCacheControl(it) else it
        }.let {
            // A turn that never thought (another model, thinking off, Continue) has no reasoning to
            // replay; DeepSeek still wants the field on it, and an empty one is accepted.
            if (shouldFillEmptyReasoning(host, hasTools = params.tools.isNotEmpty())) it.withEmptyReasoningFilled() else it
        }
        return buildJsonObject {
            put("model", params.model.modelId)
            openAiPromptCacheKey(host, params.sessionId)?.let { put("prompt_cache_key", it) }
            put("messages", messagesArray)

            if (isModelAllowTemperature(params.model)) {
                if (params.temperature != null) put("temperature", params.temperature)
                if (params.topP != null) put("top_p", params.topP)
            }
            if (params.maxTokens != null) {
                // Reasoning-model hosts reject `max_tokens` with a 400:
                // mirror the temperature gate and send `max_completion_tokens` for them.
                if (usesMaxCompletionTokens(params.model)) {
                    put("max_completion_tokens", params.maxTokens)
                } else {
                    put("max_tokens", params.maxTokens)
                }
            }

            put("stream", stream)
            if (stream) {
                if (host != "api.mistral.ai") { // mistral 不支持 stream_options
                    put("stream_options", buildJsonObject {
                        put("include_usage", true)
                    })
                }
            }

            // open router适配
            if(isOpenRouter) {
                // Ask OpenRouter to report the real generation cost in the usage object
                // (surfaced per-message in the UI). Works for both streamed and non-streamed.
                put("usage", buildJsonObject {
                    put("include", true)
                })
                params.sessionId?.let { put("session_id", it) }
                if(params.model.outputModalities.contains(Modality.IMAGE)) {
                    put("modalities", buildJsonArray {
                        add("image")
                        add("text")
                    })
                }
                // Provider routing preferences (sort/order/only/ignore/max_price/...).
                // Forces require_parameters when the request carries tools so a provider
                // that can't do tool-calling isn't picked and silently drops them.
                val hasTools = params.model.abilities.contains(ModelAbility.TOOL) && params.tools.isNotEmpty()
                buildProviderObject(providerSetting.routing, hasToolsOrSchema = hasTools)?.let {
                    put("provider", it)
                }
                // Fallback models: tried in order when the primary `model` is down,
                // rate-limited, or refuses on moderation.
                buildFallbackModelsArray(params.model.modelId, providerSetting.routing)?.let {
                    put("models", it)
                }
            }

            if (params.model.abilities.contains(ModelAbility.REASONING)) {
                val level = params.reasoningLevel
                when (host) {
                    "openrouter.ai" -> {
                        // https://openrouter.ai/docs/use-cases/reasoning-tokens
                        put("reasoning", buildJsonObject {
                            when (level) {
                                ReasoningLevel.OFF -> put("effort", "none")
                                ReasoningLevel.AUTO -> put("enabled", true)
                                else -> put("effort", level.effort)
                            }
                        })
                    }

                    "dashscope.aliyuncs.com" -> {
                        // 阿里云百炼
                        // https://bailian.console.aliyun.com/console?tab=doc#/doc/?type=model&url=https%3A%2F%2Fhelp.aliyun.com%2Fdocument_detail%2F2870973.html&renderType=iframe
                        put("enable_thinking", level.isEnabled)
                        if (level != ReasoningLevel.AUTO) put("thinking_budget", level.budgetTokens)
                    }

                    "ark.cn-beijing.volces.com" -> {
                        // 豆包 (火山)
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                    }

                    "api.mistral.ai" -> {
                        // Mistral 不支持
                    }

                    "chat.intern-ai.org.cn" -> {
                        // 书生
                        // https://internlm.intern-ai.org.cn/api/document?lang=zh
                        put("thinking_mode", level.isEnabled)
                    }

                    "api.siliconflow.cn" -> {
                        // https://docs.siliconflow.cn/cn/userguide/capabilities/reasoning#3-1-api-%E5%8F%82%E6%95%B0
                        val modelId = params.model.modelId
                        val siliconflowThinkingModels = setOf(
                            "Pro/moonshotai/Kimi-K2.5",
                            "Pro/zai-org/GLM-5",
                            "Pro/zai-org/GLM-5.1",
                            "Pro/zai-org/GLM-4.7",
                            "deepseek-ai/DeepSeek-V3.2",
                            "Pro/deepseek-ai/DeepSeek-V3.2",
                            "Qwen/Qwen3.5-397B-A17B",
                            "Qwen/Qwen3.5-122B-A10B",
                            "Qwen/Qwen3.5-35B-A3B",
                            "Qwen/Qwen3.5-27B",
                            "Qwen/Qwen3.5-9B",
                            "Qwen/Qwen3.5-4B",
                            "zai-org/GLM-4.6",
                            "Qwen/Qwen3-8B",
                            "Qwen/Qwen3-14B",
                            "Qwen/Qwen3-32B",
                            "Qwen/Qwen3-30B-A3B",
                            "tencent/Hunyuan-A13B-Instruct",
                            "zai-org/GLM-4.5V",
                            "deepseek-ai/DeepSeek-V3.1-Terminus",
                            "Pro/deepseek-ai/DeepSeek-V3.1-Terminus",
                            "deepseek-ai/DeepSeek-V4-Flash",
                            "Pro/deepseek-ai/DeepSeek-V4-Flash",
                            "deepseek-ai/DeepSeek-V4-Pro",
                            "Pro/deepseek-ai/DeepSeek-V4-Pro",
                        )
                        if (modelId in siliconflowThinkingModels) {
                            put("enable_thinking", level.isEnabled)
                        }
                    }

                    "aiping.cn" -> {
                        put("enable_thinking", level.isEnabled)
                    }

                    "open.bigmodel.cn" -> {
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                    }

                    "api.xiaomimimo.com", "token-plan-cn.xiaomimimo.com" -> {
                        // 小米 MiMo
                        // https://mimo.mi.com/docs/zh-CN/api/chat/openai-api
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                    }

                    "api.moonshot.cn" -> {
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                            // K2.6 的 thinking.keep 默认为 null（忽略历史思考），思考开启时
                            // 需显式传 "all" 才是保留式思考；文档推荐与 enabled 搭配（#1586）
                            if (level.isEnabled && ModelRegistry.KIMI_K2_6.match(params.model.modelId)) {
                                put("keep", "all")
                            }
                        })
                    }

                    "api.deepseek.com" -> {
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                        if (level.isEnabled && level != ReasoningLevel.AUTO) {
                            val effort = when (level) {
                                ReasoningLevel.MEDIUM, ReasoningLevel.HIGH -> "high"
                                ReasoningLevel.MAX -> "max"
                                else -> level.effort
                            }
                            put("reasoning_effort", effort)
                        }
                    }

                    "integrate.api.nvidia.com" -> {
                        if ("deepseek-v4" in params.model.modelId.lowercase()) {
                            if (level != ReasoningLevel.AUTO) {
                                val effort = when (level) {
                                    ReasoningLevel.XHIGH, ReasoningLevel.MAX -> "max"
                                    ReasoningLevel.OFF -> "none"
                                    else -> "high"
                                }
                                put("reasoning_effort", effort)
                            }
                        } else {
                            if (level != ReasoningLevel.AUTO) {
                                put("reasoning_effort", if (level.effort == "none") "low" else level.effort)
                            }
                        }
                    }

                    "opencode.ai" -> {
                        if (level != ReasoningLevel.AUTO) {
                            // Clamped like the OpenAI branch.
                            put("reasoning_effort", openCodeChatEffort(level))
                        }
                    }

                    else -> {
                        // OpenAI 官方
                        // 文档中，completions API 只支持 "low", "medium", "high"
                        if (level != ReasoningLevel.AUTO) {
                            // OpenAI itself takes none..max (which ones depends on the model;
                            // OpenAIProvider steps down once if a model rejects the level).
                            // Other OpenAI-compatible hosts keep the low/medium/high clamp.
                            put("reasoning_effort", if (host == "api.openai.com") level.effort else openAiChatEffort(level))
                        }
                    }
                }
            }

            if (params.model.abilities.contains(ModelAbility.TOOL) && params.tools.isNotEmpty()) {
                putJsonArray("tools") {
                    params.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function")
                            put("function", buildJsonObject {
                                put("name", tool.name)
                                put("description", tool.description)
                                put(
                                    "parameters",
                                    json.encodeToJsonElement(
                                        tool.parameters()
                                            ?: InputSchema.Obj(properties = JsonObject(emptyMap()))
                                    )
                                )
                            })
                        })
                    }
                }
            }
        }.mergeCustomBody(params.customBody)
    }

    // Mirrors the native ClaudeProvider's breakpoint placement, but in OpenAI message
    // shape: mark the static system prefix and the cacheable conversation prefix (the
    // second-to-last user turn). Two of OpenRouter's four allowed breakpoints.
    private fun insertOpenRouterCacheControl(messages: JsonArray): JsonArray {
        val systemIndex = messages.indexOfLast {
            it.jsonObject["role"]?.jsonPrimitive?.contentOrNull == "system"
        }
        val userIndices = messages.mapIndexedNotNull { index, msg ->
            if (msg.jsonObject["role"]?.jsonPrimitive?.contentOrNull == "user") index else null
        }
        val userTarget = if (userIndices.size >= 2) userIndices[userIndices.size - 2] else -1

        if (systemIndex < 0 && userTarget < 0) return messages

        return JsonArray(messages.mapIndexed { index, msg ->
            when (index) {
                // System: breakpoint on the FIRST (stable) block so the volatile block
                // (memory / recent chats) after it does not invalidate the cached prefix.
                systemIndex -> msg.jsonObject.withCacheControlOnFirstBlock()
                userTarget -> msg.jsonObject.withCacheControlOnLastBlock()
                else -> msg
            }
        })
    }

    private fun JsonObject.withCacheControlOnFirstBlock(): JsonObject {
        val ephemeral = buildJsonObject { put("type", "ephemeral") }
        val newContent: JsonArray = when (val content = this["content"]) {
            is JsonPrimitive -> buildJsonArray {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", content.contentOrNull ?: "")
                    put("cache_control", ephemeral)
                })
            }

            is JsonArray -> {
                if (content.isEmpty()) return this
                JsonArray(content.mapIndexed { idx, block ->
                    if (idx == 0 && block is JsonObject) {
                        JsonObject(block + ("cache_control" to ephemeral))
                    } else block
                })
            }

            else -> return this
        }
        return JsonObject(this + ("content" to newContent))
    }

    // Attach cache_control to the last content block, promoting a plain-string content
    // to the array form that can carry the field.
    private fun JsonObject.withCacheControlOnLastBlock(): JsonObject {
        val ephemeral = buildJsonObject { put("type", "ephemeral") }
        val newContent: JsonArray = when (val content = this["content"]) {
            is JsonPrimitive -> buildJsonArray {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", content.contentOrNull ?: "")
                    put("cache_control", ephemeral)
                })
            }

            is JsonArray -> {
                if (content.isEmpty()) return this
                JsonArray(content.mapIndexed { idx, block ->
                    if (idx == content.lastIndex && block is JsonObject) {
                        JsonObject(block + ("cache_control" to ephemeral))
                    } else block
                })
            }

            else -> return this
        }
        return JsonObject(this + ("content" to newContent))
    }

    /**
     * Model families that require `max_completion_tokens`: the
     * temperature-gated reasoning set (OpenAI o*, GPT-5) plus the dotted GPT-5.x / GPT-6
     * minors the GPT_5 matcher intentionally excludes. Kimi is NOT here - it only rejects
     * temperature, not max_tokens.
     */
    private fun usesMaxCompletionTokens(model: Model): Boolean {
        val id = model.modelId.lowercase()
        return ModelRegistry.OPENAI_O_MODELS.match(model.modelId) ||
            ModelRegistry.GPT_5.match(model.modelId) ||
            Regex("^gpt-5\\.[0-9]|^gpt-6").containsMatchIn(id)
    }

    private fun isModelAllowTemperature(model: Model): Boolean {
        val isMoonshotRestricted = ModelRegistry.KIMI_K2_5.match(model.modelId) ||
                ModelRegistry.KIMI_K2_6.match(model.modelId) ||
                ModelRegistry.KIMI_K3.match(model.modelId) ||
                ModelRegistry.KIMI_K3_ALIAS.match(model.modelId)
        return !ModelRegistry.OPENAI_O_MODELS.match(model.modelId) &&
               !ModelRegistry.GPT_5.match(model.modelId) &&
               !isDottedGptReasoningModel(model.modelId) &&
               !isMoonshotRestricted
    }

    private fun buildMessages(
        messages: List<UIMessage>,
        includeHistoryReasoning: Boolean = true,
        openRouterCache: Boolean = false,
        includeOpenRouterReasoningDetails: Boolean = false,
        supportInputModalities: List<Modality> = listOf(Modality.TEXT, Modality.IMAGE),
    ) = buildJsonArray {
        val filteredMessages = messages.filter { it.isValidToUpload() }

        filteredMessages.forEach { message ->
            if (message.role == MessageRole.ASSISTANT) {
                addAssistantMessages(
                    message = message,
                    includeReasoning = includeHistoryReasoning,
                    includeOpenRouterReasoningDetails = includeOpenRouterReasoningDetails,
                    supportInputModalities = supportInputModalities,
                )
            } else {
                addNonAssistantMessage(
                    message,
                    openRouterCache = openRouterCache,
                    supportInputModalities = supportInputModalities,
                )
            }
        }
    }

    private fun JsonArrayBuilder.addAssistantMessages(
        message: UIMessage,
        includeReasoning: Boolean,
        includeOpenRouterReasoningDetails: Boolean,
        supportInputModalities: List<Modality>,
    ) {
        val groups = groupPartsByToolBoundary(message.parts)
        val contentBuffer = mutableListOf<UIMessagePart>()
        var reasoningPart: UIMessagePart.Reasoning? = null

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    // 从当前 group 中提取 reasoning（保持顺序）
                    if (includeReasoning) {
                        group.parts.filterIsInstance<UIMessagePart.Reasoning>().firstOrNull()?.let {
                            reasoningPart = it
                        }
                    }
                    group.parts
                        .filter { it is UIMessagePart.Text || it is UIMessagePart.Image }
                        .forEach { contentBuffer.add(it) }
                }

                is PartGroup.Tools -> {
                    // 输出 assistant 消息（包含累积的内容 + tool_calls）
                    buildAssistantMessageJson(
                        contentParts = contentBuffer,
                        tools = group.tools,
                        reasoningPart = reasoningPart,
                        supportInputModalities = supportInputModalities,
                        includeOpenRouterReasoningDetails = includeOpenRouterReasoningDetails,
                    )?.let { assistantMessage ->
                        add(assistantMessage)
                    }
                    contentBuffer.clear()
                    reasoningPart = null // 清空，下一个 group 可能有新的 reasoning

                    // 紧跟 tool 结果消息: 同一批工具调用的结果必须全部连续输出, 中间不能
                    // 插入任何其他消息, 否则部分 provider 会报 "no tool output found for
                    // tool call" (issue #104). ChatCompletions 的 role:"tool" 内容必须始终
                    // 是纯字符串, 图片改为在本批全部结果之后统一以一条 role:"user" 消息带出。
                    val liftedImages = mutableListOf<Pair<UIMessagePart.Tool, UIMessagePart.Image>>()
                    group.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("role", "tool")
                            put("name", tool.toolName)
                            put("tool_call_id", tool.toolCallId)
                            put("content", tool.toToolResultContent(supportInputModalities))
                        })
                        if (Modality.IMAGE in supportInputModalities) {
                            tool.output.filterIsInstance<UIMessagePart.Image>().forEach { image ->
                                liftedImages.add(tool to image)
                            }
                        }
                    }
                    // Image lift: ChatCompletions tool messages are text-only, so any
                    // UIMessagePart.Image returned by a tool would be invisible to a
                    // vision-capable model otherwise. Emit a single follow-up user message,
                    // after every tool result of this batch, that carries those images so
                    // the model actually sees them on its next turn (e.g. take_screenshot,
                    // take_photo, etc.), while keeping tool_call/tool_result pairing intact.
                    if (liftedImages.isNotEmpty()) {
                        add(buildJsonObject {
                            put("role", "user")
                            putJsonArray("content") {
                                liftedImages.forEach { (tool, image) ->
                                    add(buildJsonObject {
                                        put("type", "text")
                                        put("text", "[Tool ${tool.toolName} produced the image below.]")
                                    })
                                    add(buildJsonObject {
                                        image.encodeBase64().onSuccess { encodedImage ->
                                            put("type", "image_url")
                                            put("image_url", buildJsonObject {
                                                put("url", encodedImage.base64)
                                            })
                                        }.onFailure {
                                            put("type", "text")
                                            put("text", "(image encode failed: ${it.message})")
                                        }
                                    })
                                }
                            }
                        })
                    }
                }
            }
        }

        // 输出剩余内容
        if (contentBuffer.isNotEmpty() || reasoningPart != null) {
            buildAssistantMessageJson(
                contentParts = contentBuffer,
                tools = emptyList(),
                reasoningPart = reasoningPart,
                supportInputModalities = supportInputModalities,
                includeOpenRouterReasoningDetails = includeOpenRouterReasoningDetails,
            )?.let { assistantMessage ->
                add(assistantMessage)
            }
        }
    }

    private fun buildAssistantMessageJson(
        contentParts: List<UIMessagePart>,
        tools: List<UIMessagePart.Tool>,
        reasoningPart: UIMessagePart.Reasoning?,
        supportInputModalities: List<Modality>,
        includeOpenRouterReasoningDetails: Boolean,
    ): JsonObject? {
        val hasUsableContent = contentParts.any { part ->
            when (part) {
                is UIMessagePart.Text -> part.text.isNotBlank()
                is UIMessagePart.Image -> part.url.isNotBlank()
                else -> false
            }
        }
        val reasoningDetails = if (includeOpenRouterReasoningDetails) {
            reasoningPart?.metadataAs<OpenRouterReasoningMetadata>()?.reasoningDetails
        } else {
            null
        }
        val hasReasoning = !reasoningPart?.reasoning.isNullOrBlank() || !reasoningDetails.isNullOrEmpty()
        if (!hasUsableContent && !hasReasoning && tools.isEmpty()) {
            return null
        }

        return buildJsonObject {
            put("role", "assistant")

            // reasoning_content
            if (hasReasoning) {
                if (!reasoningDetails.isNullOrEmpty()) {
                    put("reasoning_details", reasoningDetails)
                } else {
                    put("reasoning_content", reasoningPart?.reasoning.orEmpty())
                }
            }

            // content
            if (contentParts.isEmpty()) {
                put("content", "")
            } else if (contentParts.size == 1 && contentParts[0] is UIMessagePart.Text) {
                put("content", (contentParts[0] as UIMessagePart.Text).text)
            } else {
                putJsonArray("content") {
                    contentParts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Text -> {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", part.text)
                                })
                            }

                            is UIMessagePart.Image -> {
                                add(buildJsonObject {
                                    if (Modality.IMAGE !in supportInputModalities) {
                                        put("type", "text")
                                        put("text", IMAGE_UNSUPPORTED_PLACEHOLDER)
                                    } else {
                                        part.encodeBase64().onSuccess { encodedImage ->
                                            put("type", "image_url")
                                            put("image_url", buildJsonObject {
                                                put("url", encodedImage.base64)
                                            })
                                        }.onFailure {
                                            Log.w(TAG, "failed to encode image to base64", it)
                                            put("type", "text")
                                            put("text", me.rerere.ai.util.IMAGE_UNREADABLE_PLACEHOLDER)
                                        }
                                    }
                                })
                            }

                            else -> {}
                        }
                    }
                }
            }

            // tool_calls
            if (tools.isNotEmpty()) {
                put("tool_calls", buildJsonArray {
                    tools.forEach { tool ->
                        add(buildJsonObject {
                            put("id", tool.toolCallId)
                            put("type", "function")
                            put("function", buildJsonObject {
                                put("name", tool.toolName)
                                // 使用 inputAsJson() 归一化，避免流式中断导致的残缺 JSON 被发送
                                // But a never-executed call whose input is
                                // not JSON must not be normalized into a fabricated `{}`; send an
                                // honest marker instead (see wireArguments).
                                put("arguments", tool.wireArguments())
                            })
                        })
                    }
                })
            }
        }
    }

    private fun JsonArrayBuilder.addNonAssistantMessage(
        message: UIMessage,
        openRouterCache: Boolean = false,
        supportInputModalities: List<Modality>,
    ) {
        add(buildJsonObject {
            put("role", JsonPrimitive(message.role.name.lowercase()))

            val textParts = message.parts.filterIsInstance<UIMessagePart.Text>()
            val allText = message.parts.isNotEmpty() && message.parts.all { it is UIMessagePart.Text }

            if (message.role == MessageRole.SYSTEM && allText && openRouterCache && textParts.size >= 2) {
                // Emit the system prompt as content blocks [stable, volatile] so the
                // cache_control breakpoint can land on the stable (first) block; the
                // volatile block after it does not bust the prefix hash.
                putJsonArray("content") {
                    // Append "\n" to every block but the last so the concatenated block
                    // text equals the "\n"-joined non-caching form below (stable\nvolatile
                    // either way); otherwise cache-on and cache-off send different prompts.
                    textParts.forEachIndexed { index, part ->
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", if (index == textParts.lastIndex) part.text else "${part.text}\n")
                        })
                    }
                }
            } else if (message.role == MessageRole.SYSTEM && allText) {
                // Non-caching path: join the stable+volatile parts into a single string,
                // byte-identical to the combined system prompt other providers received.
                put("content", textParts.joinToString("\n") { it.text })
            } else if (message.parts.isOnlyTextPart()) {
                put("content", message.parts.filterIsInstance<UIMessagePart.Text>().first().text)
            } else {
                putJsonArray("content") {
                    message.parts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Text -> {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", part.text)
                                })
                            }

                            is UIMessagePart.Image -> {
                                add(buildJsonObject {
                                    if (Modality.IMAGE !in supportInputModalities) {
                                        put("type", "text")
                                        put("text", IMAGE_UNSUPPORTED_PLACEHOLDER)
                                    } else {
                                        part.encodeBase64().onSuccess { encodedImage ->
                                            put("type", "image_url")
                                            put("image_url", buildJsonObject {
                                                put("url", encodedImage.base64)
                                            })
                                        }.onFailure {
                                            Log.w(TAG, "failed to encode image to base64", it)
                                            put("type", "text")
                                            put("text", me.rerere.ai.util.IMAGE_UNREADABLE_PLACEHOLDER)
                                        }
                                    }
                                })
                            }

                            is UIMessagePart.Audio, is UIMessagePart.Video -> {
                                // An audio/video attachment used
                                // to be dropped here, so a turn that carried only an attachment
                                // serialised as `"content": []` and the provider answered with
                                // an opaque 400 ("content must not be empty"). Name the drop so
                                // the turn stays valid and the user can see why.
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", ATTACHMENT_UNSUPPORTED_PLACEHOLDER)
                                })
                            }

                            else -> {}
                        }
                    }
                }
            }
        })
    }

    private fun UIMessagePart.Tool.toToolResultContent(supportInputModalities: List<Modality>): JsonElement {
        // ChatCompletions role:"tool" content must always be a plain string (issue #104):
        // providers reject array content there. Images go out separately as a lifted
        // role:"user" message (see addAssistantMessages), so here they only leave a
        // truthful placeholder pointing at that follow-up message.
        val supportsImageInput = Modality.IMAGE in supportInputModalities
        return JsonPrimitive(output.mapNotNull { part ->
            when (part) {
                is UIMessagePart.Text -> part.text
                is UIMessagePart.Image -> if (supportsImageInput) {
                    "[Image output attached in the following user message]"
                } else {
                    "[Image output omitted: current model does not support image input]"
                }
                else -> null
            }
        }.joinToString("\n"))
    }

    private fun parseMessage(jsonObject: JsonObject): UIMessage {
        val role = MessageRole.valueOf(
            jsonObject["role"]?.jsonPrimitive?.contentOrNull?.uppercase() ?: "ASSISTANT"
        )

        // 也许支持其他模态的输出content?
        val contentElement = jsonObject["content"]
        // content可能是字符串, 也可能是block数组(如[{type:"text",text:"..."}]); 数组时拼接text块, 否则文本会丢失
        val content = contentElement?.jsonPrimitiveOrNull?.contentOrNull
            ?: (contentElement as? JsonArray)?.mapNotNull { block ->
                val obj = block.jsonObjectOrNull ?: return@mapNotNull null
                if (obj["type"]?.jsonPrimitiveOrNull?.contentOrNull == "text") {
                    obj["text"]?.jsonPrimitiveOrNull?.contentOrNull
                } else {
                    null
                }
            }?.joinToString("") ?: ""
        val reasoning = jsonObject["reasoning_content"]?.jsonPrimitiveOrNull?.contentOrNull
            ?: jsonObject["reasoning"]?.jsonPrimitiveOrNull?.contentOrNull
            ?: jsonObject["content"]?.takeIf { it is JsonArray }?.let { arr ->
                // Mistral接口
                // {"id":"","object":"chat.completion.chunk","created":1772351733,"model":"magistral-medium-2509","choices":[{"index":0,"delta":{"content":[{"type":"thinking","thinking":[{"type":"text","text":"好的"}]}]},"finish_reason":null}]}
                arr.jsonArrayOrNull?.getOrNull(0)?.jsonObject?.get("thinking")?.jsonArrayOrNull?.getOrNull(0)?.jsonObjectOrNull?.get(
                    "text"
                )?.jsonPrimitiveOrNull?.contentOrNull
            }
        val reasoningMetadata = jsonObject["reasoning_details"]?.jsonArrayOrNull?.let {
            OpenRouterReasoningMetadata(reasoningDetails = it).toMetadata()
        }
        val toolCalls = jsonObject["tool_calls"] as? JsonArray ?: JsonArray(emptyList())
        val images = jsonObject["images"] as? JsonArray ?: JsonArray(emptyList())
        // DeepSeek's tool-call markup leaking into the text; see DsmlToolCalls.kt.
        val dsml = recoverDsmlToolCalls(content, reasoning, hasNativeToolCalls = toolCalls.isNotEmpty())
        val dsmlScope = java.util.UUID.randomUUID().toString().take(8)

        return UIMessage(
            role = role,
            parts = buildList {
                if (!dsml.reasoning.isNullOrEmpty() || reasoningMetadata != null) {
                    add(
                        UIMessagePart.Reasoning(
                            reasoning = dsml.reasoning.orEmpty(),
                            createdAt = Clock.System.now(),
                            finishedAt = null,
                            metadata = reasoningMetadata,
                        )
                    )
                }
                toolCalls.forEach { toolCalls ->
                    val type = toolCalls.jsonObject["type"]?.jsonPrimitive?.contentOrNull
                    if (!type.isNullOrEmpty() && type != "function") {
                        // Skip unsupported tool-call types rather than throwing, which would
                        // crash the stream. Today only "function" is handled.
                        Log.w(TAG, "skipping unsupported tool call type: $type")
                        return@forEach
                    }
                    val toolCallId = toolCalls.jsonObject["id"]?.jsonPrimitive?.contentOrNull
                    val toolName =
                        toolCalls.jsonObject["function"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
                    val arguments =
                        toolCalls.jsonObject["function"]?.jsonObject?.get("arguments")?.jsonPrimitive?.contentOrNull
                    add(
                        UIMessagePart.Tool(
                            toolCallId = toolCallId ?: "",
                            toolName = toolName ?: "",
                            input = arguments ?: "",
                            output = emptyList()
                        )
                    )
                }
                dsml.calls.forEachIndexed { index, call ->
                    add(
                        UIMessagePart.Tool(
                            toolCallId = dsmlCallId(dsmlScope, index),
                            toolName = call.name,
                            input = call.argumentsJson,
                            output = emptyList(),
                        )
                    )
                }
                if (dsml.content.isNotEmpty()) add(UIMessagePart.Text(dsml.content))
                images.forEach { image ->
                    val imageObject = image.jsonObjectOrNull ?: return@forEach
                    val type = imageObject["type"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                    if (type != "image_url") return@forEach
                    val url = imageObject["image_url"]?.jsonObjectOrNull?.get("url")?.jsonPrimitive?.contentOrNull ?: return@forEach
                    // OpenRouter image models return data:image/<mime>;base64,... for any mime
                    // (png/jpeg/webp). Parse mime-agnostically; the old png-hardcoded substring
                    // returned garbage for non-png images.
                    val parsed = parseImageDataUri(url) ?: return@forEach
                    add(UIMessagePart.Image(parsed.base64))
                }
            },
            annotations = parseAnnotations(
                jsonArray = jsonObject["annotations"]?.jsonArrayOrNull ?: JsonArray(
                    emptyList()
                )
            ),
        )
    }

    private fun parseAnnotations(jsonArray: JsonArray): List<UIMessageAnnotation> {
        return jsonArray.mapNotNull { element ->
            val type =
                element.jsonObject["type"]?.jsonPrimitive?.contentOrNull
            when (type) {
                "url_citation" -> {
                    UIMessageAnnotation.UrlCitation(
                        title = element.jsonObject["url_citation"]?.jsonObject?.get("title")?.jsonPrimitive?.contentOrNull
                            ?: "",
                        url = element.jsonObject["url_citation"]?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                            ?: "",
                    )
                }

                else -> {
                    // Newer providers add annotation types (file_citation, web_search_result,
                    // ...). Skip unknown/missing types instead of throwing, which would crash
                    // the whole stream for the user.
                    Log.w(TAG, "skipping unknown annotation type: $type")
                    null
                }
            }
        }
    }

    private fun parseTokenUsage(jsonObject: JsonObject?): TokenUsage? {
        if (jsonObject == null) return null
        return TokenUsage(
            promptTokens = jsonObject["prompt_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            completionTokens = jsonObject["completion_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            totalTokens = jsonObject["total_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            // 各 provider 汇报缓存命中的字段形状不统一，按方言兜底解析（#1576）：
            // OpenAI 嵌套 -> Moonshot 顶层 cached_tokens -> DeepSeek prompt_cache_hit_tokens
            cachedTokens = jsonObject["prompt_tokens_details"]?.jsonObjectOrNull?.get("cached_tokens")?.jsonPrimitive?.intOrNull
                ?: jsonObject["cached_tokens"]?.jsonPrimitive?.intOrNull
                ?: jsonObject["prompt_cache_hit_tokens"]?.jsonPrimitive?.intOrNull
                ?: 0,
            reasoningTokens = jsonObject["completion_tokens_details"]?.jsonObjectOrNull
                ?.get("reasoning_tokens")?.jsonPrimitive?.intOrNull ?: 0,
            // OpenRouter reports the generation cost (USD) here when the request asks for it
            // via usage:{include:true}. Other OpenAI-compatible providers omit it -> null.
            cost = jsonObject["cost"]?.jsonPrimitive?.doubleOrNull
        )
    }

    private fun List<UIMessagePart>.isOnlyTextPart(): Boolean {
        val gonnaSend = filter { it is UIMessagePart.Text || it is UIMessagePart.Image }.size
        val texts = filter { it is UIMessagePart.Text }.size
        return gonnaSend == texts && texts == 1
    }
}

/**
 * Clamps mirrored from the correct end of the codebase (grokReasoningEffort /
 * codexReasoningEffort): OpenAI's chat-completions surface accepts low/medium/high only, so
 * xhigh/max are sent as "high" instead of being rejected; the "none" effort degrades to
 * "low" (it means thinking-off, which this surface cannot express).
 */
internal fun openAiChatEffort(level: ReasoningLevel): String = when (level) {
    ReasoningLevel.XHIGH, ReasoningLevel.MAX -> "high"
    else -> if (level.effort == "none") "low" else level.effort
}

/** OpenCode's gateway proxies OpenAI-style models: clamp the same way (no raw xhigh/max). */
internal fun openCodeChatEffort(level: ReasoningLevel): String = when (level) {
    ReasoningLevel.XHIGH, ReasoningLevel.MAX -> "high"
    else -> level.effort
}

/**
 * Whether assistant reasoning must be replayed in the request history.
 *
 * The user-facing switch normally decides. DeepSeek is the exception: with `tools` present it
 * rejects a request whose assistant turns dropped their `reasoning_content` (HTTP 400), so the
 * switch cannot be honoured verbatim there - honouring it produces a request we know will fail.
 * Pure so the rule is testable without building a request.
 */
internal fun shouldReplayReasoning(configured: Boolean, host: String, hasTools: Boolean): Boolean =
    configured || (host.endsWith("api.deepseek.com") && hasTools)

/**
 * DeepSeek with `tools` wants `reasoning_content` on every earlier assistant turn, even one that
 * has none (a reply from another model, thinking off, a Continue): an omitted field is a 400.
 */
internal fun shouldFillEmptyReasoning(host: String, hasTools: Boolean): Boolean =
    host.endsWith("api.deepseek.com") && hasTools

/** Every assistant message with no reasoning of its own gets `"reasoning_content": ""`. */
internal fun JsonArray.withEmptyReasoningFilled(): JsonArray = JsonArray(
    map { message ->
        val obj = message as? JsonObject
        if (obj != null &&
            obj["role"]?.jsonPrimitive?.contentOrNull == "assistant" &&
            "reasoning_content" !in obj &&
            "reasoning_details" !in obj
        ) {
            JsonObject(obj + ("reasoning_content" to JsonPrimitive("")))
        } else {
            message
        }
    },
)

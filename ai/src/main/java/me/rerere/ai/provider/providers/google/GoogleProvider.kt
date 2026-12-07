package me.rerere.ai.provider.providers.google

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.EmbeddingGenerationParams
import me.rerere.ai.provider.EmbeddingGenerationResult
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.ui.ImageAspectRatio
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.google.vertex.ServiceAccountTokenProvider
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.provider.stream.requireBounded
import me.rerere.ai.provider.stream.ContentBlockedException
import me.rerere.ai.provider.stream.StreamClosedBeforeTerminalException
import me.rerere.ai.provider.stream.PromptBlockedException
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.provider.stream.StreamLiveness
import me.rerere.ai.provider.stream.launchByteHeartbeats
import me.rerere.ai.provider.stream.withByteLiveness
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.MessageChunk
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessageChoice
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.awaitCredentialSafe
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.markFailedForHttpStatus
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.configureSessionHeaders
import me.rerere.ai.util.encodeBase64
import me.rerere.ai.util.mimeType
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.redactSecrets
import me.rerere.ai.util.sanitizeForGeminiSchema
import me.rerere.ai.util.toHeaders
import me.rerere.ai.util.withRetryAfter
import me.rerere.common.android.Logging
import me.rerere.common.http.await
import me.rerere.common.http.getByKey
import me.rerere.common.http.jsonPrimitiveOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import org.apache.commons.text.StringEscapeUtils
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val TAG = "GoogleProvider"

/**
 * Every category the generative-language API accepts on `safetySettings`.
 */
val GOOGLE_SAFETY_CATEGORIES = listOf(
    "HARM_CATEGORY_HARASSMENT",
    "HARM_CATEGORY_HATE_SPEECH",
    "HARM_CATEGORY_SEXUALLY_EXPLICIT",
    "HARM_CATEGORY_DANGEROUS_CONTENT",
    "HARM_CATEGORY_CIVIC_INTEGRITY",
)

/**
 * What Cloud Code Assist accepts, which is the same list minus civic integrity: sending that one
 * fails the whole request with a 400 naming the offending element, even though the error text
 * lists the category as allowed.
 */
val CODE_ASSIST_SAFETY_CATEGORIES =
    GOOGLE_SAFETY_CATEGORIES - "HARM_CATEGORY_CIVIC_INTEGRITY"

class GoogleProvider(private val client: OkHttpClient, context: Context? = null) : Provider<ProviderSetting.Google> {
    private val keyRoulette = if (context != null) KeyRoulette.lru(context) else KeyRoulette.default()
    private val serviceAccountTokenProvider by lazy {
        ServiceAccountTokenProvider(client)
    }

    private fun buildUrl(providerSetting: ProviderSetting.Google, path: String): HttpUrl {
        return if (!providerSetting.vertexAI) {
            "${providerSetting.baseUrl}/$path".toHttpUrl()
        } else if (providerSetting.useServiceAccount) {
            "https://aiplatform.googleapis.com/v1/projects/${providerSetting.projectId}/locations/${providerSetting.location}/$path".toHttpUrl()
        } else {
            "https://aiplatform.googleapis.com/v1/$path".toHttpUrl()
        }
    }

    /**
     * Returns the built request AND the api key it used (null for the
     * Vertex service-account path, which authenticates via bearer token): the call sites
     * need the key to park it on a rejecting response, the same way ChatCompletionsAPI does.
     */
    private suspend fun transformRequest(
        providerSetting: ProviderSetting.Google,
        request: Request,
        sessionId: String? = null,
    ): Pair<Request, String?> {
        return if (providerSetting.vertexAI && providerSetting.useServiceAccount) {
            val accessToken = serviceAccountTokenProvider.fetchAccessToken(
                serviceAccountEmail = providerSetting.serviceAccountEmail.trim(),
                privateKeyPem = StringEscapeUtils.unescapeJson(providerSetting.privateKey.trim()),
            )
            request.newBuilder()
                .addHeader("Authorization", "Bearer $accessToken")
                .build() to null
        } else {
            val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString(), sessionId)
            val built = if (providerSetting.vertexAI) {
                request.newBuilder()
                    .url(request.url.newBuilder().addQueryParameter("key", key).build())
                    .build()
            } else {
                request.newBuilder()
                    .addHeader("x-goog-api-key", key)
                    .build()
            }
            built to key
        }
    }

    override suspend fun listModels(providerSetting: ProviderSetting.Google): List<Model> =
        withContext(Dispatchers.IO) {
            // Vertex's publisher listing lives under publishers/google/models;
            // the bare `models` path 404s there.
            val modelsPath = if (providerSetting.vertexAI) "publishers/google/models?pageSize=100" else "models?pageSize=100"
            val url = buildUrl(providerSetting = providerSetting, path = modelsPath)
            val (request, usedKey) = transformRequest(
                providerSetting = providerSetting,
                request = Request.Builder()
                    .url(url)
                    .get()
                    .build()
            )
            val response = client.awaitCredentialSafe(request)
            if (response.isSuccessful) {
                val body = me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.LIST_BYTES)
                if (Logging.isDebugLoggingEnabled()) {
                    Log.d(TAG, "listModels: $body")
                }
                val bodyObject = json.parseToJsonElement(body).jsonObject
                val models = bodyObject["models"]?.jsonArray ?: return@withContext emptyList()

                models.mapNotNull {
                    val modelObject = it.jsonObject

                    // 忽略非chat/embedding模型
                    // A Gemini-compatible endpoint can omit these keys;
                    // skip the entry instead of NPE-ing the whole listing.
                    // The VERTEX publisher listing omits the field as a rule, and skipping
                    // dropped the entire catalog: on the Vertex path absent = generative.
                    val methods =
                        modelObject["supportedGenerationMethods"]?.jsonArray
                            ?.mapNotNull { method -> runCatching { method.jsonPrimitive.content }.getOrNull() }
                    if (methods == null) {
                        if (!providerSetting.vertexAI) return@mapNotNull null
                    } else if ("generateContent" !in methods && "embedContent" !in methods) {
                        return@mapNotNull null
                    }

                    Model(
                        modelId = modelObject["name"]?.jsonPrimitive?.contentOrNull
                            ?.substringAfter("/") ?: return@mapNotNull null,
                        displayName = modelObject["displayName"]?.jsonPrimitive?.contentOrNull
                            ?: return@mapNotNull null,
                        type = if (methods != null && "generateContent" !in methods) ModelType.EMBEDDING else ModelType.CHAT,
                    )
                }
            } else {
                // Phase 11.3 - surface the failure instead of masquerading as "no models":
                // a bad key or a 5xx looked identical to an empty catalog.
                throw me.rerere.ai.util.httpErrorFromResponse(response.code, me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.ERROR_BYTES), response.headers)
            }
        }

    /**
     * Balance readout for Google-shaped endpoints (x-goog-api-key auth);
     * the settings editor already exposed the balance option for this shape.
     */
    override suspend fun getBalance(providerSetting: ProviderSetting.Google): String = withContext(Dispatchers.IO) {
        val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString())
        val url = if (providerSetting.balanceOption.apiPath.startsWith("http")) {
            providerSetting.balanceOption.apiPath
        } else {
            "${providerSetting.baseUrl}${providerSetting.balanceOption.apiPath}"
        }
        val request = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", key)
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

    /**
     * Gemini API embeddings: `models/{model}:batchEmbedContents`, one request per input, vectors
     * back in input order (`embeddings[].values`). Vertex AI embeds through a different endpoint
     * shape, so a Vertex provider is refused with a plain message instead of a confusing 404.
     */
    override suspend fun generateEmbedding(
        providerSetting: ProviderSetting.Google,
        params: EmbeddingGenerationParams,
    ): EmbeddingGenerationResult = withContext(Dispatchers.IO) {
        require(params.input.isNotEmpty()) { "Embedding input cannot be empty" }
        require(!providerSetting.vertexAI) { "Embeddings are not supported on Vertex AI; use a Gemini API key provider" }
        val modelName = "models/${params.model.modelId}"
        val requestBody = buildJsonObject {
            putJsonArray("requests") {
                params.input.forEach { text ->
                    add(
                        buildJsonObject {
                            put("model", modelName)
                            putJsonObject("content") {
                                putJsonArray("parts") { add(buildJsonObject { put("text", text) }) }
                            }
                            params.dimensions?.let { put("outputDimensionality", it) }
                        },
                    )
                }
            }
        }.mergeCustomBody(params.customBody)
        val url = buildUrl(providerSetting = providerSetting, path = "$modelName:batchEmbedContents")
        val (request, usedKey) = transformRequest(
            providerSetting = providerSetting,
            request = Request.Builder()
                .url(url)
                .headers(params.customHeaders.toHeaders())
                .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
                .build(),
        )
        // The key must not follow a redirect to another host.
        val response = client.awaitCredentialSafe(request)
        if (!response.isSuccessful) {
            usedKey?.let { keyRoulette.markFailedForHttpStatus(providerSetting.id.toString(), it, response.code) }
            val errorBody = me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.ERROR_BYTES)
            throw me.rerere.ai.util.HttpException("Failed to generate embedding: ${response.code} $errorBody", response.code)
        }
        val bodyStr = me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.CHAT_BYTES)
        val embeddings = json.parseToJsonElement(bodyStr).jsonObject["embeddings"]?.jsonArray
            ?: error("No embeddings in response")
        EmbeddingGenerationResult(
            model = params.model.modelId,
            embeddings = embeddings.map { element ->
                val values = element.jsonObject["values"]?.jsonArray ?: error("No values in embedding")
                values.map { it.jsonPrimitive.content.toFloat() }
            },
        )
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.Google,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult = withContext(Dispatchers.IO) {
        val requestBody = buildCompletionRequestBody(messages, params)

        val url = buildUrl(
            providerSetting = providerSetting,
            path = if (providerSetting.vertexAI) {
                "publishers/google/models/${params.model.modelId}:generateContent"
            } else {
                "models/${params.model.modelId}:generateContent"
            }
        )

        val (request, usedKey) = transformRequest(
            providerSetting = providerSetting,
            request = Request.Builder()
                .url(url)
                .headers(params.customHeaders.toHeaders())
                .configureSessionHeaders(url.toString(), params.sessionId)
                .post(
                    json.encodeToString(requestBody).toRequestBody("application/json".toMediaType())
                )
                .configureReferHeaders(providerSetting.baseUrl)
                .build(),
            // Full-protocol round - same key-affinity contract as ChatCompletionsAPI:
            // one conversation stays on one account so provider-side prompt caches hit.
            sessionId = params.sessionId,
        )

        val response = client.newCall(request).await()
        if (!response.isSuccessful) {
            usedKey?.let { keyRoulette.markFailedForHttpStatus(providerSetting.id.toString(), it, response.code) }
            // Same parsing as listModels and the stream path: Google's own message from the
            // error envelope as the text, the status code kept for retry classification, and
            // the server's requested wait (retry-after or RetryInfo.retryDelay).
            val errorBody = me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.ERROR_BYTES)
            throw me.rerere.ai.util.httpErrorFromResponse(response.code, errorBody, response.headers)
        }

        val bodyStr = me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.CHAT_BYTES)
        val bodyJson = json.parseToJsonElement(bodyStr).jsonObject

        // Full-protocol round - a blocked prompt has no candidates; without this check
        // it surfaced as a status-less IllegalStateException that the retry loop treated
        // as retryable (wasted replays) and that failover could not classify.
        val blockedReason = bodyJson["promptFeedback"]?.jsonObject
            ?.get("blockReason")?.jsonPrimitive?.contentOrNull
        if (blockedReason != null) throw PromptBlockedException(blockedReason)

        val candidate = bodyJson["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
            ?: error("No candidates in response")
        // Classify an output-side block before any content parsing: the
        // retry loop suppresses the replay while cross-provider failover stays available.
        ContentBlockedException
            .fromFinishReason(candidate["finishReason"]?.jsonPrimitive?.contentOrNull)
            ?.let { throw it }
        TextGenerationResult(
            id = Uuid.random().toString(),
            model = params.model.modelId,
            message = parseMessage(candidate),
            finishReason = candidate["finishReason"]?.jsonPrimitive?.contentOrNull,
            usage = parseUsageMeta(bodyJson["usageMetadata"] as? JsonObject),
        )
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.Google,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = callbackFlow {
        val requestBody = buildCompletionRequestBody(messages, params)

        val url = buildUrl(
            providerSetting = providerSetting,
            path = if (providerSetting.vertexAI) {
                "publishers/google/models/${params.model.modelId}:streamGenerateContent"
            } else {
                "models/${params.model.modelId}:streamGenerateContent"
            }
        ).newBuilder().addQueryParameter("alt", "sse").build()

        val (request, usedKey) = transformRequest(
            providerSetting = providerSetting,
            request = Request.Builder()
                .url(url)
                .headers(params.customHeaders.toHeaders())
                .configureSessionHeaders(url.toString(), params.sessionId)
                .post(
                    json.encodeToString(requestBody).toRequestBody("application/json".toMediaType())
                )
                .configureReferHeaders(providerSetting.baseUrl)
                .build(),
            sessionId = params.sessionId,
        )

        if (Logging.isDebugLoggingEnabled()) {
            Log.i(TAG, "streamText: ${json.encodeToString(redactSecrets(requestBody))}")
        }

        val responseId = Uuid.random().toString()
        val decoder = GoogleStreamDecoder(responseId, params.model.modelId)

        fun sendChunks(chunks: Iterable<StreamChunk>) {
            chunks.forEach { chunk ->
                trySend(chunk).onFailure { e ->
                    Log.w(TAG, "onEvent: chunk dropped (${e?.message})")
                }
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
                    Log.i(TAG, "onEvent: $data")
                }

                try {
                    val result = decoder.accept(SseEvent(id = id, event = type, data = data).requireBounded())
                    sendChunks(result.chunks)
                    if (result.completed) close()
                } catch (e: PromptBlockedException) {
                    // Full-protocol round - a prompt block is a typed IOException raised by
                    // the decoder; it used to fall into the generic skip branch below, so
                    // the stream ended as a bare completion with an empty reply, no error
                    // card and no cross-provider failover. Terminate with the typed cause.
                    Log.e(TAG, "Stream terminated: prompt blocked (${e.reason})")
                    close(e)
                } catch (e: ContentBlockedException) {
                    // Output-side block; typed so the retry loop suppresses
                    // the replay while failover stays available.
                    Log.e(TAG, "Stream terminated: content blocked (${e.reason})")
                    close(e)
                } catch (e: IllegalStateException) {
                    // Deliberate stream termination raised by the decoder itself, not a
                    // parse failure. Payload dropped from the log line (metadata only).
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

            override fun onFailure(
                eventSource: EventSource,
                t: Throwable?,
                response: Response?
            ) {
                var exception = t

                Log.w(TAG, "onFailure: ${t?.message}", t)

                if (response != null && !response.isSuccessful) {
                    // Park the exact key this stream used.
                    usedKey?.let { keyRoulette.markFailedForHttpStatus(providerSetting.id.toString(), it, response.code) }
                }

                try {
                    if (t == null && response != null) {
                        // Stripped responses are expected here (see HttpBodyLimit).
                        val bodyStr = me.rerere.ai.util.HttpBodyLimit.readCappedStringOrEmpty(response, me.rerere.ai.util.HttpBodyLimit.ERROR_BYTES)
                        if (!bodyStr.isNullOrEmpty()) {
                            if (Logging.isDebugLoggingEnabled()) {
                                Log.d(TAG, "onFailure: error body $bodyStr")
                            }
                            // Parses the Google error envelope ({"error":{...}}) and keeps
                            // response.code on the exception so the retry guards can tell a
                            // deterministic 4xx from a transient failure.
                            exception = me.rerere.ai.util.httpErrorFromResponse(response.code, bodyStr, response.headers)
                        } else {
                            exception = me.rerere.ai.util.HttpException(
                                "Unknown error: ${response.code}",
                                response.code,
                            ).withRetryAfter(response.headers, null)
                        }
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "onFailure: failed to parse error body", e)
                    exception = e
                } finally {
                    close(exception ?: Exception("Stream failed"))
                }
            }

            override fun onClosed(eventSource: EventSource) {
                if (decoder.sawTerminalMarker) {
                    sendChunks(decoder.onClosed())
                    close()
                } else {
                    // A clean close without the provider's terminal marker is
                    // a truncated reply, not success (mirrors the Responses transport).
                    close(StreamClosedBeforeTerminalException())
                }
            }
        }

        // Keep-alive comments never reach the listener; their bytes still prove the host is alive.
        val liveness = StreamLiveness()
        val beats = launchByteHeartbeats(liveness)
        val eventSource = EventSources.createFactory(client.withByteLiveness(liveness))
                .newEventSource(request, listener)

        awaitClose {
            beats.cancel()
            eventSource.cancel()
        }
        // trySend 在缓冲满时会静默丢弃 delta，导致回复中间缺字 (#1295)，因此缓冲必须无界
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

    /**
     * Map one decoded `streamGenerateContent` payload onto a [MessageChunk], or null when it
     * carries no candidates yet.
     *
     * Public alongside [buildCompletionRequestBody] so the Cloud Code Assist transport can reuse
     * the Gemini wire format it wraps: that API takes the same request body under a `request` key
     * and returns the same candidates under a `response` key, so a second copy of the part
     * decoding would only give the two transports room to drift apart.
     *
     * [toolIds] must be ONE instance per stream: id-less calls get their ids from it, and a
     * tracker per event would hand every event the same first id.
     */
    fun parseStreamCandidates(
        jsonData: JsonObject,
        model: Model,
        toolIds: GeminiToolCallIds = GeminiToolCallIds(),
    ): MessageChunk? {
        val candidates = jsonData["candidates"]?.jsonArray ?: return null
        if (candidates.isEmpty()) return null
        return MessageChunk(
            id = Uuid.random().toString(),
            model = model.modelId,
            choices = candidates.mapIndexed { index, candidate ->
                val candidateObj = candidate.jsonObject
                val content = candidateObj["content"]?.jsonObject
                val groundingMetadata = candidateObj["groundingMetadata"]?.jsonObject
                val finishReason = candidateObj["finishReason"]?.jsonPrimitive?.contentOrNull

                val message = content?.let {
                    parseMessage(buildJsonObject {
                        put("role", JsonPrimitive("model"))
                        put("content", it)
                        groundingMetadata?.let { groundingMetadata ->
                            put("groundingMetadata", groundingMetadata)
                        }
                    }, toolIds)
                }

                UIMessageChoice(
                    index = index,
                    delta = message,
                    message = null,
                    finishReason = finishReason
                )
            },
            usage = parseUsageMeta(jsonData["usageMetadata"] as? JsonObject)
        )
    }

    fun buildCompletionRequestBody(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        safetyCategories: List<String> = GOOGLE_SAFETY_CATEGORIES,
    ): JsonObject = buildJsonObject {
        // EVERY system message, not only the first: the loop's system tail (memory, the date) was
        // dropped, and buildContents leaves them all out of the contents.
        val systemMessages = messages.filter { it.role == MessageRole.SYSTEM }
        if (systemMessages.isNotEmpty() && !params.model.outputModalities.contains(Modality.IMAGE)) {
            put("systemInstruction", buildJsonObject {
                putJsonArray("parts") {
                    add(buildJsonObject {
                        put(
                            "text",
                            systemMessages.flatMap { it.parts }.filterIsInstance<UIMessagePart.Text>()
                                // The default join separator is
                                // ", ", which spliced separate prompt blocks into one run-on
                                // sentence. A newline keeps them as distinct instructions.
                                .joinToString("\n") { it.text })
                    })
                }
            })
        }

        // Generation config
        put("generationConfig", buildJsonObject {
            if (params.temperature != null) put("temperature", params.temperature)
            if (params.topP != null) put("topP", params.topP)
            if (params.maxTokens != null) put("maxOutputTokens", params.maxTokens)
            if (params.model.outputModalities.contains(Modality.IMAGE)) {
                put("responseModalities", buildJsonArray {
                    add(JsonPrimitive("TEXT"))
                    add(JsonPrimitive("IMAGE"))
                })
            }
            if (params.model.abilities.contains(ModelAbility.REASONING)) {
                put("thinkingConfig", buildJsonObject {
                    put("includeThoughts", true)

                    val isGeminiPro =
                        params.model.modelId.contains(Regex("2\\.5.*pro", RegexOption.IGNORE_CASE))

                    when (params.reasoningLevel) {
                        ReasoningLevel.AUTO -> {} // 自动模式，不设置参数

                        ReasoningLevel.OFF -> {
                            val levels = geminiThinkingLevels(params.model.modelId)
                            if (levels != null) {
                                put("thinkingLevel", geminiThinkingLevelFor(params.reasoningLevel, levels).uppercase())
                            } else if (!isGeminiPro) {
                                put("thinkingBudget", 0)
                                put("includeThoughts", false)
                            }
                        }

                        else -> {
                            val levels = geminiThinkingLevels(params.model.modelId)
                            if (levels != null) {
                                put("thinkingLevel", geminiThinkingLevelFor(params.reasoningLevel, levels).uppercase())
                            } else {
                                put("thinkingBudget", clampGemini2Budget(params.model.modelId, params.reasoningLevel.budgetTokens))
                            }
                        }
                    }
                })
            }
        })

        // Contents (user messages)
        put(
            "contents",
            buildContents(messages, unsignedCallSignature = unsignedCallSignatureFor(params.model.modelId))
        )

        // Client function tools and model built-in tools share the same array.
        val useFunctionTools =
            params.tools.isNotEmpty() && params.model.abilities.contains(ModelAbility.TOOL)
        val useBuiltInTools = params.model.tools.any {
            it == BuiltInTools.Search || it == BuiltInTools.UrlContext
        }
        if (useFunctionTools || useBuiltInTools) {
            put("tools", buildJsonArray {
                if (useFunctionTools) {
                    add(buildJsonObject {
                        put("functionDeclarations", buildJsonArray {
                            params.tools.forEach { tool ->
                                add(buildJsonObject {
                                    put("name", JsonPrimitive(tool.name))
                                    put("description", JsonPrimitive(tool.description))
                                    val parameters = tool.parameters()
                                    if (parameters != null) {
                                        put(
                                            key = "parameters",
                                            element = json.encodeToJsonElement(parameters)
                                                .sanitizeForGeminiSchema()
                                        )
                                    }
                                })
                            }
                        })
                    })
                }
                if (useBuiltInTools) {
                    params.model.tools.forEach { builtInTool ->
                        when (builtInTool) {
                            BuiltInTools.Search -> {
                                add(buildJsonObject {
                                    put("googleSearch", buildJsonObject {})
                                })
                            }

                            BuiltInTools.UrlContext -> {
                                add(buildJsonObject {
                                    put("urlContext", buildJsonObject {})
                                })
                            }

                            else -> {}
                        }
                    }
                }
            })
        }
        if (useFunctionTools && useBuiltInTools) {
            put("toolConfig", buildJsonObject {
                put("includeServerSideToolInvocations", true)
            })
        }

        // Safety Settings
        putJsonArray("safetySettings") {
            safetyCategories.forEach { category ->
                add(buildJsonObject {
                    put("category", category)
                    put("threshold", "OFF")
                })
            }
        }
    }.mergeCustomBody(params.customBody)

    private fun commonRoleToGoogleRole(role: MessageRole): String {
        return when (role) {
            MessageRole.USER -> "user"
            MessageRole.SYSTEM -> "system"
            MessageRole.ASSISTANT -> "model"
            MessageRole.TOOL -> "user" // google api中, tool结果是用户role发送的
        }
    }

    private fun googleRoleToCommonRole(role: String): MessageRole {
        return when (role) {
            "user" -> MessageRole.USER
            "system" -> MessageRole.SYSTEM
            "model" -> MessageRole.ASSISTANT
            else -> error("Unknown role $role")
        }
    }

    private fun parseMessage(
        message: JsonObject,
        toolIds: GeminiToolCallIds = GeminiToolCallIds(),
    ): UIMessage {
        val role = googleRoleToCommonRole(
            message["role"]?.jsonPrimitive?.contentOrNull ?: "model"
        )
        val content = message["content"]?.jsonObject ?: error("No content")
        val parts = parseMessageParts(content["parts"]?.jsonArray, toolIds)

        val groundingMetadata = message["groundingMetadata"]?.jsonObject
        if (me.rerere.common.android.Logging.isDebugLoggingEnabled()) {
            Log.i(TAG, "parseMessage: $groundingMetadata")
        }
        val annotations = parseSearchGroundingMetadata(groundingMetadata)

        return UIMessage(
            role = role,
            parts = parts,
            annotations = annotations
        )
    }

    private fun parseSearchGroundingMetadata(jsonObject: JsonObject?): List<UIMessageAnnotation> {
        if (jsonObject == null) return emptyList()
        val groundingChunks = jsonObject["groundingChunks"]?.jsonArray ?: emptyList()
        val chunks = groundingChunks.mapNotNull { chunk ->
            val web = chunk.jsonObject["web"]?.jsonObject ?: return@mapNotNull null
            val uri = web["uri"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val title = web["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            UIMessageAnnotation.UrlCitation(
                title = title,
                url = uri
            )
        }
        if (me.rerere.common.android.Logging.isDebugLoggingEnabled()) {
            Log.i(TAG, "parseSearchGroundingMetadata: $chunks")
        }
        return chunks
    }

    private fun parseMessageParts(
        parts: JsonArray?,
        toolIds: GeminiToolCallIds,
    ): List<UIMessagePart> = buildList {
        parts.orEmpty().forEachIndexed { index, element ->
            val part = parseMessagePart(element.jsonObject, index, toolIds) ?: return@forEachIndexed
            if (part !is UIMessagePart.ServerTool) {
                add(part)
                return@forEachIndexed
            }

            val existingIndex = indexOfFirst {
                it is UIMessagePart.ServerTool && it.toolCallId == part.toolCallId
            }
            if (existingIndex < 0) {
                add(part)
            } else {
                val existing = get(existingIndex) as UIMessagePart.ServerTool
                set(
                    existingIndex, existing.copy(
                        toolName = part.toolName.ifBlank { existing.toolName },
                        input = part.input ?: existing.input,
                        output = part.output ?: existing.output,
                        status = if (part.isFinished) part.status else existing.status,
                        metadata = mergeGoogleMetadata(existing.metadata, part.metadata),
                    )
                )
            }
        }
    }

    private fun parseMessagePart(
        jsonObject: JsonObject,
        index: Int,
        toolIds: GeminiToolCallIds,
    ): UIMessagePart? {
        return when {
            jsonObject.containsKey("text") -> {
                val thought = jsonObject["thought"]?.jsonPrimitive?.booleanOrNull ?: false
                val text = jsonObject["text"]?.jsonPrimitive?.content ?: ""
                if (thought) UIMessagePart.Reasoning(
                    reasoning = text,
                    createdAt = Clock.System.now(),
                    finishedAt = null,
                    metadata = jsonObject.toGoogleThoughtMetadata(),
                ) else UIMessagePart.Text(
                    text = text,
                    metadata = jsonObject.toGoogleThoughtMetadata(),
                )
            }

            jsonObject.containsKey("functionCall") -> {
                val functionCall = jsonObject["functionCall"]!!.jsonObject
                val name = functionCall["name"]!!.jsonPrimitive.content
                // A response may omit the call id; [toolIds] (one per stream) mints it. See
                // [GeminiToolCallIds] for the rules.
                val argsJson = json.encodeToString(functionCall["args"])
                val toolCallId = functionCall["id"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
                    ?: toolIds.idFor(name, argsJson)
                UIMessagePart.Tool(
                    toolCallId = toolCallId,
                    toolName = name,
                    input = argsJson,
                    output = emptyList(),
                    metadata = GoogleThoughtMetadata(
                        thoughtSignature = jsonObject["thoughtSignature"]?.jsonPrimitive?.contentOrNull,
                    ).toMetadata()
                )
            }

            jsonObject.containsKey("toolCall") -> {
                val toolCall = jsonObject["toolCall"]!!.jsonObject
                UIMessagePart.ServerTool(
                    toolCallId = toolCall["id"]?.jsonPrimitive?.contentOrNull
                        ?: Uuid.random().toString(),
                    toolName = toolCall["toolType"]?.jsonPrimitive?.contentOrNull ?: "",
                    input = toolCall["args"],
                    status = ServerToolStatus.IN_PROGRESS,
                    metadata = ServerToolMetadata(
                        protocol = ServerToolProtocol.GOOGLE_GENERATE_CONTENT,
                        call = jsonObject,
                        callIndex = index,
                    ).toMetadata(),
                )
            }

            jsonObject.containsKey("toolResponse") -> {
                val toolResponse = jsonObject["toolResponse"]!!.jsonObject
                UIMessagePart.ServerTool(
                    toolCallId = toolResponse["id"]?.jsonPrimitive?.contentOrNull
                        ?: Uuid.random().toString(),
                    toolName = toolResponse["toolType"]?.jsonPrimitive?.contentOrNull ?: "",
                    output = toolResponse["response"],
                    status = ServerToolStatus.COMPLETED,
                    metadata = ServerToolMetadata(
                        protocol = ServerToolProtocol.GOOGLE_GENERATE_CONTENT,
                        result = jsonObject,
                        resultIndex = index,
                    ).toMetadata(),
                )
            }

            jsonObject.containsKey("inlineData") -> {
                val inlineData = jsonObject["inlineData"]!!.jsonObject
                val mime = inlineData["mimeType"]?.jsonPrimitive?.content ?: "image/png"
                val data = inlineData["data"]?.jsonPrimitive?.content ?: ""
                val thought = jsonObject["thought"]?.jsonPrimitive?.booleanOrNull ?: false
                val thoughtSignature = jsonObject["thoughtSignature"]?.jsonPrimitive?.contentOrNull
                require(mime.startsWith("image/")) {
                    "Only image mime type is supported"
                }
                // 如果是思考过程中的草稿图，直接忽略
                if (thought) {
                    return UIMessagePart.Reasoning(
                        reasoning = "[Draft Image]\n",
                        createdAt = Clock.System.now(),
                        finishedAt = null
                    )
                }
                UIMessagePart.Image(
                    // Every other producer/consumer in this codebase (Base64ImageToLocalFileTransformer,
                    // FileEncoder.encodeBase64, etc.) expects a proper data URL, not a bare payload -
                    // see issue #37.
                    url = "data:$mime;base64,$data",
                    metadata = GoogleThoughtMetadata(thoughtSignature = thoughtSignature)
                        .takeIf { thoughtSignature != null }
                        ?.toMetadata()
                )
            }

            else -> {
                Log.w(TAG, "parseMessagePart: skipping unrecognized part, keys=${jsonObject.keys}")
                null
            }
        }
    }

    private fun buildContents(messages: List<UIMessage>): JsonArray = buildContents(messages, null)

    private fun buildContents(messages: List<UIMessage>, unsignedCallSignature: String?): JsonArray {
        return buildJsonArray {
            withAvStandIns(messages.filter { it.role != MessageRole.SYSTEM && it.isValidToUpload() })
                .forEach { message ->
                    if (message.role == MessageRole.ASSISTANT) {
                        addModelMessage(message, unsignedCallSignature)
                    } else {
                        addUserMessage(message)
                    }
                }
        }
    }

    private fun JsonArrayBuilder.addModelMessage(message: UIMessage, unsignedCallSignature: String? = null) {
        val groups = groupPartsByToolBoundary(message.parts)
        val partsBuffer = mutableListOf<JsonObject>()
        // Forward thoughtSignature from any preceding Reasoning part to the next Tool
        // part that doesn't already carry one. Gemini emits the signature on the thought
        // (text + thought=true), but Reasoning parts are not sent back to Gemini in
        // continuation requests — without forwarding, the next functionCall arrives
        // unsigned and Gemini rejects with "Function call is missing a thought_signature
        // in functionCall parts". Tracked across the message's parts list so cross-chunk
        // streaming (thought in chunk N, functionCall in chunk N+1) still attaches the
        // signature when the assistant message is finally serialized.
        var carriedSig: String? = null

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    // Track most recent reasoning signature for the next tool group.
                    group.parts.forEach { part ->
                        if (part is UIMessagePart.Reasoning) {
                            part.metadataAs<GoogleThoughtMetadata>()?.thoughtSignature
                                ?.takeIf { it.isNotBlank() }
                                ?.let { carriedSig = it }
                        }
                    }
                    group.parts.flatMap { it.toGoogleParts() }.forEach { partsBuffer.add(it) }
                }

                is PartGroup.Tools -> {
                    // 添加 functionCall 到 parts 缓冲
                    group.tools.forEachIndexed { index, tool ->
                        val unsigned = tool.metadataAs<GoogleThoughtMetadata>()?.thoughtSignature.isNullOrBlank()
                        val effective = when {
                            unsigned && carriedSig != null ->
                                tool.copy(metadata = GoogleThoughtMetadata(thoughtSignature = carriedSig).toMetadata())
                            // A call with no signature at all (made by another model, or cut off
                            // before its signature arrived): Gemini 3 rejects the whole request
                            // ("Function call is missing a thought_signature"), so the first call
                            // of the step carries Google's documented placeholder instead.
                            unsigned && index == 0 && unsignedCallSignature != null ->
                                tool.copy(metadata = GoogleThoughtMetadata(thoughtSignature = unsignedCallSignature).toMetadata())
                            else -> tool
                        }
                        partsBuffer.add(effective.toFunctionCallPart())
                    }
                    carriedSig = null  // consumed by this tool group

                    // 输出 model 消息 (skip if every part dropped - an empty "parts" array is an
                    // invalid Google payload, matching the guard on the tail flush below)
                    if (partsBuffer.isNotEmpty()) {
                        add(buildJsonObject {
                            put("role", "model")
                            putJsonArray("parts") { partsBuffer.forEach { add(it) } }
                        })
                    }
                    partsBuffer.clear()

                    // 紧跟 functionResponse
                    add(buildJsonObject {
                        put("role", "user")
                        putJsonArray("parts") {
                            group.tools.forEach { add(it.toFunctionResponsePart()) }
                        }
                    })
                }
            }
        }

        // 输出剩余内容
        if (partsBuffer.isNotEmpty()) {
            add(buildJsonObject {
                put("role", "model")
                putJsonArray("parts") { partsBuffer.forEach { add(it) } }
            })
        }
    }

    private fun JsonArrayBuilder.addUserMessage(message: UIMessage) {
        val parts = message.parts.flatMap { it.toGoogleParts() }
        // Skip the turn entirely if every part was dropped (e.g. an unencodable image) - an
        // empty "parts" array is an invalid Google payload.
        if (parts.isEmpty()) return
        add(buildJsonObject {
            put("role", commonRoleToGoogleRole(message.role))
            putJsonArray("parts") { parts.forEach { add(it) } }
        })
    }

    private fun UIMessagePart.toGoogleParts(): List<JsonObject> = when (this) {
        is UIMessagePart.ServerTool -> toGoogleServerToolParts()
        else -> listOfNotNull(toGooglePart())
    }

    private fun UIMessagePart.toGooglePart(): JsonObject? = when (this) {
        is UIMessagePart.Text -> {
            val thoughtSignature = metadataAs<GoogleThoughtMetadata>()?.thoughtSignature
            buildJsonObject {
                put("text", text)
                thoughtSignature?.let { put("thoughtSignature", it) }
            }
        }

        is UIMessagePart.Reasoning -> {
            val thoughtSignature = metadataAs<GoogleThoughtMetadata>()?.thoughtSignature
            buildJsonObject {
                put("text", reasoning)
                put("thought", true)
                thoughtSignature?.let { put("thoughtSignature", it) }
            }
        }

        is UIMessagePart.Image -> {
            val result = encodeBase64(false)
            if (result.isFailure) {
                logDroppedPart("Image", url)
            }
            result.getOrNull()?.let { encoded ->
                buildJsonObject {
                    put("inlineData", buildJsonObject {
                        put("mimeType", encoded.mimeType)
                        put("data", encoded.base64)
                    })
                    metadataAs<GoogleThoughtMetadata>()?.thoughtSignature?.let {
                        put("thoughtSignature", it)
                    }
                }
            }
        }

        is UIMessagePart.Video -> avPart("Video", url, encodeBase64(false)) { mimeType() }

        is UIMessagePart.Audio -> avPart("Audio", url, encodeBase64(false)) { mimeType() }

        else -> null
    }

    /**
     * An audio or video part as inlineData with its real MIME type. One too large to send goes
     * as a note in its place, so the model can say why it can't hear or watch it; any other
     * failure drops the part (logged).
     */
    private fun avPart(partType: String, url: String, encoded: Result<String>, mimeType: () -> String): JsonObject? {
        encoded.exceptionOrNull()?.let { failure ->
            if (failure is me.rerere.ai.util.AvTooLargeException) {
                return buildJsonObject { put("text", "[$partType not sent: ${failure.message}]") }
            }
            logDroppedPart(partType, url)
            return null
        }
        return buildJsonObject {
            put("inlineData", buildJsonObject {
                put("mimeType", mimeType())
                put("data", encoded.getOrThrow())
            })
        }
    }

    // Never log the payload itself - only the part type and the url scheme - so this stays safe
    // even though the caller passes a base64 payload's URL.
    private fun logDroppedPart(partType: String, url: String) {
        val scheme = url.substringBefore(':', missingDelimiterValue = "none")
        Log.w(TAG, "toGooglePart: dropping unencodable $partType part, url scheme=$scheme")
    }

    private fun UIMessagePart.Tool.toFunctionCallPart() = buildJsonObject {
        put("functionCall", buildJsonObject {
            if (toolCallId.isNotBlank()) {
                put("id", toolCallId)
            }
            put("name", toolName)
            put("args", inputAsJson())
            // The unconditional put(id) here overwrote the blank-guarded one
            // above, making the guard dead; blank ids now truly omit the field.
        })
        metadataAs<GoogleThoughtMetadata>()?.thoughtSignature?.let {
            put("thoughtSignature", it)
        }
    }

    private fun UIMessagePart.Tool.toFunctionResponsePart() = buildJsonObject {
            put("functionResponse", buildJsonObject {
                if (toolCallId.isNotBlank()) {
                    put("id", toolCallId)
                }
                put("name", toolName)
                // Dropped the duplicate unconditional put(id) (same as the
                // functionCall side: it made the blank-id guard dead).

                // 1. 拆分出纯文本部分
                val textParts = output.filterIsInstance<UIMessagePart.Text>()
                
                // 2. 提取所有的多模态(图片/视频/音频)，并直接转为 Google 要求的格式
                // 过滤出最终包含 inlineData 的数据块
                val mediaGoogleParts = output
                    .filter { it !is UIMessagePart.Text }
                    .mapNotNull { it.toGooglePart() }
                    .filter { it.containsKey("inlineData") } 

                // 3. 构建给模型看的结构化 response 节点
                put("response", buildJsonObject {
                    // 处理文本结果
                    if (textParts.isNotEmpty()) {
                        put(
                            "result", 
                            textParts.joinToString("\n") { it.text }
                        )
                    } else if (mediaGoogleParts.isEmpty()) {
                        // 如果工具啥都没返回，给个兜底成功状态
                        put("result", " ")
                    }

                    // 处理媒体数据（图片、音频、视频），打上 $ref 标签
                    mediaGoogleParts.forEachIndexed { index, _ ->
                        val refName = "media_ref_$index"
                        put(refName, buildJsonObject {
                            put("\$ref", refName)
                        })
                    }
                })

                // 4. 将真实的 Base64 多媒体数据挂载到 parts 中，并建立指针绑定
                if (mediaGoogleParts.isNotEmpty()) {
                    putJsonArray("parts") {
                        mediaGoogleParts.forEachIndexed { index, googlePart ->
                            val refName = "media_ref_$index"
                            val inlineData = googlePart["inlineData"]!!.jsonObject

                            add(buildJsonObject {
                                // 重新组装 inlineData，并在内部注入 displayName
                                put("inlineData", buildJsonObject {
                                    // 复制原有的 mimeType 和 data
                                    inlineData.forEach { (k, v) -> put(k, v) }
                                    // 添加能够让 $ref 认出它的唯一名称
                                    put("displayName", refName)
                                })
                                
                                // 保留可能存在的其他字段
                                googlePart.forEach { (k, v) ->
                                    if (k != "inlineData") put(k, v)
                                }
                            })
                        }
                    }
                }
            })
        }

    private fun UIMessagePart.ServerTool.toGoogleServerToolParts(): List<JsonObject> {
        val metadata = metadataAs<ServerToolMetadata>()
        val protocol = metadata?.protocol
        if (protocol != null && protocol != ServerToolProtocol.GOOGLE_GENERATE_CONTENT) {
            return emptyList()
        }

        return buildList {
            metadata?.call?.let(::add)
            metadata?.result?.let(::add)
        }
    }

    private fun JsonObject.toGoogleThoughtMetadata() =
        this["thoughtSignature"]?.jsonPrimitive?.contentOrNull?.let {
            GoogleThoughtMetadata(thoughtSignature = it).toMetadata()
        }

    private fun mergeGoogleMetadata(first: JsonObject?, second: JsonObject?): JsonObject? = when {
        first == null -> second
        second == null -> first
        else -> JsonObject(first + second)
    }

    private fun parseUsageMeta(jsonObject: JsonObject?): TokenUsage? {
        if (jsonObject == null) {
            return null
        }
        val promptTokens = jsonObject["promptTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val thoughtTokens = jsonObject["thoughtsTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val cachedTokens = jsonObject["cachedContentTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val candidatesTokens = jsonObject["candidatesTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val totalTokens = jsonObject["totalTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        return TokenUsage(
            promptTokens = promptTokens,
            completionTokens = candidatesTokens + thoughtTokens,
            totalTokens = totalTokens,
            cachedTokens = cachedTokens
        )
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams
    ): Flow<ImageGenerationItem> = flow {
        require(providerSetting is ProviderSetting.Google) {
            "Expected Google provider setting"
        }

        // Gemini image models ("Nano Banana") answer generateContent; only Imagen serves :predict.
        if (!isImagenModel(params.model.modelId)) {
            val items = withContext(Dispatchers.IO) {
                (1..params.numOfImages.coerceIn(1, 4)).flatMap {
                    geminiImages(providerSetting, params.model, params.prompt, emptyList(), params.aspectRatio, params.customHeaders, params.customBody)
                }
            }
            if (items.isEmpty()) error("No images in response (the model may have refused the prompt).")
            items.forEach { emit(it) }
            return@flow
        }

        val items = withContext(Dispatchers.IO) {
            val requestBody = buildJsonObject {
                putJsonArray("instances") {
                    add(buildJsonObject {
                        put("prompt", params.prompt)
                    })
                }
                putJsonObject("parameters") {
                    put("sampleCount", params.numOfImages)
                    put(
                        "aspectRatio", when (params.aspectRatio) {
                            ImageAspectRatio.SQUARE -> "1:1"
                            ImageAspectRatio.LANDSCAPE -> "16:9"
                            ImageAspectRatio.PORTRAIT -> "9:16"
                        }
                    )
                }
            }.mergeCustomBody(params.customBody)

            val url = buildUrl(
                providerSetting = providerSetting,
                path = if (providerSetting.vertexAI) {
                    "publishers/google/models/${params.model.modelId}:predict"
                } else {
                    "models/${params.model.modelId}:predict"
                }
            )

            val (request, usedKey) = transformRequest(
                providerSetting = providerSetting,
                request = Request.Builder()
                    .url(url)
                    .headers(params.customHeaders.toHeaders())
                    .post(
                        json.encodeToString(requestBody).toRequestBody("application/json".toMediaType())
                    )
                    .configureReferHeaders(providerSetting.baseUrl)
                    .build()
            )

            val response = client.newCall(request).await()
            if (!response.isSuccessful) {
                usedKey?.let { keyRoulette.markFailedForHttpStatus(providerSetting.id.toString(), it, response.code) }
                error("Failed to generate image: ${response.code} ${me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.ERROR_BYTES)}")
            }

            val limit = me.rerere.ai.util.HttpBodyLimit.imageBytes(params.numOfImages)
            val bodyStr = me.rerere.ai.util.HttpBodyLimit.readWithinOrNull(response, limit)
                ?: error("The image response is too large (over ${limit / (1024 * 1024)} MB).")
            val bodyJson = json.parseToJsonElement(bodyStr).jsonObject

            val predictions = bodyJson["predictions"]?.jsonArray ?: error("No predictions in response")

            predictions.mapNotNull { prediction ->
                val predictionObj = prediction.jsonObject
                val bytesBase64Encoded = predictionObj["bytesBase64Encoded"]?.jsonPrimitive?.contentOrNull

                if (bytesBase64Encoded != null) {
                    ImageGenerationItem(
                        data = bytesBase64Encoded,
                        mimeType = "image/png"
                    )
                } else {
                    null
                }
            }
        }

        if (items.isEmpty()) error("No images in response (the model may have refused the prompt).")

        items.forEach { item ->
            emit(item)
        }
    }

    /** A Gemini image model edits: the source images go in as inlineData beside the instruction. */
    override suspend fun editImage(
        providerSetting: ProviderSetting,
        params: me.rerere.ai.provider.ImageEditParams,
    ): Flow<ImageGenerationItem> = flow {
        require(providerSetting is ProviderSetting.Google) { "Expected Google provider setting" }
        require(params.images.isNotEmpty()) { "At least one image is required" }
        require(!isImagenModel(params.model.modelId)) {
            "Imagen models can't edit an image here. Pick a Gemini image model (Nano Banana) to edit."
        }
        val items = withContext(Dispatchers.IO) {
            val sources = params.images.map { path ->
                val file = java.io.File(path)
                require(file.isFile) { "Image file does not exist: $path" }
                geminiImageMime(file) to java.util.Base64.getEncoder().encodeToString(file.readBytes())
            }
            (1..params.numOfImages.coerceIn(1, 4)).flatMap {
                geminiImages(providerSetting, params.model, params.prompt, sources, params.aspectRatio, params.customHeaders, params.customBody)
            }
        }
        if (items.isEmpty()) error("No images in response (the model may have refused the edit).")
        items.forEach { emit(it) }
    }

    /**
     * One generateContent call to a Gemini image model asking for IMAGE output; its images come
     * back through the chat decoder's inlineData path (draft images it thought with are dropped).
     */
    private suspend fun geminiImages(
        providerSetting: ProviderSetting.Google,
        model: Model,
        prompt: String,
        sources: List<Pair<String, String>>,
        aspectRatio: ImageAspectRatio,
        customHeaders: List<me.rerere.ai.provider.CustomHeader>,
        customBody: List<me.rerere.ai.provider.CustomBody>,
    ): List<ImageGenerationItem> {
        val url = buildUrl(
            providerSetting = providerSetting,
            path = if (providerSetting.vertexAI) {
                "publishers/google/models/${model.modelId}:generateContent"
            } else {
                "models/${model.modelId}:generateContent"
            },
        )
        val body = buildGeminiImageRequestBody(prompt, sources, aspectRatio).mergeCustomBody(customBody)
        val (request, usedKey) = transformRequest(
            providerSetting = providerSetting,
            request = Request.Builder()
                .url(url)
                .headers(customHeaders.toHeaders())
                .post(json.encodeToString(body).toRequestBody("application/json".toMediaType()))
                .configureReferHeaders(providerSetting.baseUrl)
                .build(),
        )
        val response = client.newCall(request).await()
        if (!response.isSuccessful) {
            usedKey?.let { keyRoulette.markFailedForHttpStatus(providerSetting.id.toString(), it, response.code) }
            error("Failed to generate image: ${response.code} ${me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.ERROR_BYTES)}")
        }
        val limit = me.rerere.ai.util.HttpBodyLimit.imageBytes(1)
        val bodyStr = me.rerere.ai.util.HttpBodyLimit.readWithinOrNull(response, limit)
            ?: error("The image response is too large (over ${limit / (1024 * 1024)} MB).")
        val candidates = json.parseToJsonElement(bodyStr).jsonObject["candidates"]?.jsonArray.orEmpty()
        return candidates.flatMap { candidate ->
            parseMessageParts(candidate.jsonObject["content"]?.jsonObject?.get("parts")?.jsonArray, GeminiToolCallIds())
                .filterIsInstance<UIMessagePart.Image>()
                .mapNotNull { image ->
                    val match = DATA_URL.matchEntire(image.url) ?: return@mapNotNull null
                    ImageGenerationItem(data = match.groupValues[2], mimeType = match.groupValues[1])
                }
        }
    }
}

/**
 * Audio and video as Gemini gets them in one request. What the app or the assistant made (an
 * assistant message's clip, a tool's audio or video: a posted video, a saved speech file) is never
 * sent again: a one-line note stands in for it. Clips he attached go inline newest first while
 * they fit [me.rerere.ai.util.AV_REQUEST_BUDGET_BYTES] together; an older one that doesn't is
 * replaced by a note. A clip over the per-file cap keeps its own note (avPart).
 */
internal fun withAvStandIns(messages: List<UIMessage>): List<UIMessage> {
    var budget = me.rerere.ai.util.AV_REQUEST_BUDGET_BYTES
    // By identity: the same clip attached twice is two parts, each counted.
    val inline: MutableSet<UIMessagePart> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
    messages.asReversed().filter { it.role == MessageRole.USER }.forEach { message ->
        message.parts.asReversed().forEach { part ->
            val url = avUrl(part) ?: return@forEach
            val size = me.rerere.ai.util.avFileSize(url) ?: return@forEach
            if (size > me.rerere.ai.util.AV_INLINE_MAX_BYTES) return@forEach
            if (size <= budget) {
                budget -= size
                inline += part
            }
        }
    }
    return messages.map { message ->
        val made = message.role != MessageRole.USER
        message.copy(
            parts = message.parts.map { part ->
                val url = avUrl(part)
                when {
                    part is UIMessagePart.Tool && part.output.any { avUrl(it) != null } -> part.copy(
                        output = part.output.map { out ->
                            avUrl(out)?.let { UIMessagePart.Text(avMadeNote(out, it, part.toolName)) } ?: out
                        },
                    )
                    url == null -> part
                    made -> UIMessagePart.Text(avMadeNote(part, url, "the assistant"))
                    part in inline -> part
                    (me.rerere.ai.util.avFileSize(url) ?: 0L) > me.rerere.ai.util.AV_INLINE_MAX_BYTES -> part
                    me.rerere.ai.util.avFileSize(url) == null -> part
                    else -> UIMessagePart.Text("[${avKind(part)} ${me.rerere.ai.util.avFileName(url)} not sent: over the size limit]")
                }
            },
        )
    }
}

private fun avUrl(part: UIMessagePart): String? = when (part) {
    is UIMessagePart.Video -> part.url
    is UIMessagePart.Audio -> part.url
    else -> null
}

private fun avKind(part: UIMessagePart): String = if (part is UIMessagePart.Video) "video" else "audio"

private fun avMadeNote(part: UIMessagePart, url: String, madeBy: String): String =
    "[${avKind(part)} ${me.rerere.ai.util.avFileName(url)} made by $madeBy, not re-sent]"

private val DATA_URL = Regex("""^data:([^;]+);base64,(.*)$""", RegexOption.DOT_MATCHES_ALL)

/** Imagen models answer :predict; every other Google image model answers generateContent. */
internal fun isImagenModel(modelId: String): Boolean = "imagen" in modelId.lowercase()

/** The MIME type a source image is sent with, from its extension (PNG when unknown). */
internal fun geminiImageMime(file: java.io.File): String = when (file.extension.lowercase()) {
    "jpg", "jpeg" -> "image/jpeg"
    "webp" -> "image/webp"
    "heic" -> "image/heic"
    "heif" -> "image/heif"
    else -> "image/png"
}

/**
 * A generateContent body for a Gemini image model (API reference, GenerationConfig): the prompt
 * and any source images ([sources] as MIME type to base64) as one user turn, IMAGE output, and
 * the shape as imageConfig.aspectRatio.
 */
internal fun buildGeminiImageRequestBody(
    prompt: String,
    sources: List<Pair<String, String>>,
    aspectRatio: ImageAspectRatio,
): JsonObject = buildJsonObject {
    putJsonArray("contents") {
        add(buildJsonObject {
            put("role", "user")
            putJsonArray("parts") {
                add(buildJsonObject { put("text", prompt) })
                sources.forEach { (mime, data) ->
                    add(buildJsonObject {
                        putJsonObject("inlineData") {
                            put("mimeType", mime)
                            put("data", data)
                        }
                    })
                }
            }
        })
    }
    putJsonObject("generationConfig") {
        putJsonArray("responseModalities") { add(JsonPrimitive("IMAGE")) }
        putJsonObject("imageConfig") {
            put(
                "aspectRatio", when (aspectRatio) {
                    ImageAspectRatio.SQUARE -> "1:1"
                    ImageAspectRatio.LANDSCAPE -> "16:9"
                    ImageAspectRatio.PORTRAIT -> "9:16"
                }
            )
        }
    }
}

/**
 * Stable tool-call id for a Gemini `functionCall` that carries no
 * id of its own.
 *
 * Gemini streams one call as several events with cumulative `args`, so a per-event random id
 * turned a single call into N Tool parts (and N executions). `name` + the part index inside
 * the event is stable for the events of one call and still separates parallel calls that
 * arrive together in one event.
 */
// `geminiToolCallId(name, index)` retired: the part index is the same
// number for every parallel call Gemini streams, so it identified the wrong thing. Identity is
// [GeminiToolCallIds], tracked per response by observed arguments.

/**
 * The thinking levels a Gemini 3+ model accepts, lowest first (Gemini thinking docs, 2026-11):
 * 3 Pro takes low/high, 3.1+ Pro low/medium/high, 3.x Flash adds minimal (not 3.8 Flash),
 * Gemini 4 low/medium/high, and Neon and Hydrogen also xhigh. Sending a level a model does not
 * list was a 400. Null for 2.x, image models and unrecognised ids, which keep `thinkingBudget`.
 */
internal fun geminiThinkingLevels(modelId: String): List<String>? {
    val id = modelId.lowercase().substringAfterLast('/')
    if ("image" in id) return null
    val match = Regex("""^gemini-(\d+)(?:\.(\d+))?-?(.*)$""").find(id) ?: return null
    val major = match.groupValues[1].toIntOrNull() ?: return null
    val minor = match.groupValues[2].toIntOrNull() ?: 0
    val rest = match.groupValues[3]
    return when {
        major >= 4 -> if ("hydrogen" in rest || "neon" in rest) listOf("low", "medium", "high", "xhigh") else listOf("low", "medium", "high")
        major == 3 && "flash" in rest -> if (minor >= 8) listOf("low", "medium", "high") else listOf("minimal", "low", "medium", "high")
        major == 3 && "pro" in rest && minor == 0 -> listOf("low", "high")
        major == 3 -> listOf("low", "medium", "high")
        else -> null
    }
}

/**
 * [budget] within a Gemini 2.x model's thinkingBudget range (Gemini thinking docs, 2026-11):
 * 2.5 Pro up to 32768, 2.5 Flash, Flash-Lite and the rest up to 24576 (Max is 32000).
 * Other ids (a Claude model behind Code Assist shares this builder) keep [budget].
 */
internal fun clampGemini2Budget(modelId: String, budget: Int): Int {
    if (geminiMajorVersion(modelId) != 2) return budget
    val max = if ("pro" in modelId.lowercase().substringAfterLast('/')) 32_768 else 24_576
    return budget.coerceAtMost(max)
}

/** [level] as the nearest accepted thinking level at or below it (else the lowest). */
internal fun geminiThinkingLevelFor(level: ReasoningLevel, allowed: List<String>): String {
    val order = listOf("minimal", "low", "medium", "high", "xhigh")
    val wanted = when (level) {
        ReasoningLevel.OFF -> "minimal"
        ReasoningLevel.LOW -> "low"
        ReasoningLevel.MEDIUM -> "medium"
        ReasoningLevel.HIGH, ReasoningLevel.AUTO -> "high"
        ReasoningLevel.XHIGH, ReasoningLevel.MAX -> "xhigh"
    }
    if (wanted in allowed) return wanted
    return (order.indexOf(wanted) downTo 0).map { order[it] }.firstOrNull { it in allowed } ?: allowed.first()
}

/**
 * Google's documented stand-in signature for function calls Gemini did not sign (history from
 * another model). Gemini 3 and later validate signatures on the current turn's calls; earlier
 * families do not, so they get nothing.
 */
internal const val GEMINI_SKIP_THOUGHT_SIGNATURE = "skip_thought_signature_validator"

internal fun unsignedCallSignatureFor(modelId: String): String? =
    GEMINI_SKIP_THOUGHT_SIGNATURE.takeIf { (geminiMajorVersion(modelId) ?: 0) >= 3 }

private val GEMINI_MAJOR_VERSION = Regex("""gemini-(\d+)""")

/** The family number in a Gemini model id ("models/gemini-3.1-pro" is 3), or null. */
internal fun geminiMajorVersion(modelId: String): Int? =
    GEMINI_MAJOR_VERSION.find(modelId.lowercase())?.groupValues?.get(1)?.toIntOrNull()

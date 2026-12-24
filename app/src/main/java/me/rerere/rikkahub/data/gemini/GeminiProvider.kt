package me.rerere.rikkahub.data.gemini

import android.util.Log
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.stream.PromptBlockedException
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.providers.google.CODE_ASSIST_SAFETY_CATEGORIES
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.MessageChunk
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.toHeaders
import me.rerere.common.android.Logging
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import me.rerere.ai.provider.stream.withSseEventCap

/**
 * Talks to Google Cloud Code Assist with a signed-in Google account instead of an API key.
 *
 * The wire format is plain Gemini wrapped one level deep: the request body goes under `request`
 * next to the account's project and the model id, and each SSE payload carries the usual
 * candidates under `response`. That lets the whole message conversion be delegated to
 * [GoogleProvider] rather than duplicated here.
 */
class GeminiProvider(
    private val client: OkHttpClient,
    private val repository: GeminiAccountRepository,
    private val json: Json,
) : Provider<ProviderSetting.GeminiOAuth> {
    private val wire = GoogleProvider(client)

    /**
     * One 401 used to mark the account INVALID for good, though Google refuses access tokens
     * before they expire. A 401 now refreshes the token once and resends the request; the account
     * becomes INVALID only when the refresh token is refused (the repository decides) or the
     * resent request is refused again.
     */
    private fun OkHttpClient.withRefreshOnUnauthorized(account: GeminiAccount): OkHttpClient =
        newBuilder().apply { interceptors().add(0, refreshOnUnauthorized(account)) }.build()

    private fun refreshOnUnauthorized(account: GeminiAccount) = okhttp3.Interceptor { chain ->
        val response = chain.proceed(chain.request())
        if (response.code != 401) return@Interceptor response
        val renewed = kotlinx.coroutines.runBlocking { repository.refreshAfterUnauthorized(account) }
            ?: return@Interceptor response
        response.close()
        val retried = chain.proceed(
            chain.request().newBuilder().header("Authorization", "Bearer ${renewed.accessToken}").build(),
        )
        // Marked on OkHttp's thread, so a Stop that cancels the stream cannot drop it.
        if (retried.code == 401) kotlinx.coroutines.runBlocking { repository.markInvalid(account.id) }
        retried
    }

    override suspend fun listModels(
        providerSetting: ProviderSetting.GeminiOAuth,
    ): List<Model> = withContext(Dispatchers.IO) {
        val account = repository.acquireAccount()
        val outcome = client.withRefreshOnUnauthorized(account).postWithEndpointFallback(GEMINI_GENERATE_ENDPOINTS, json) { endpoint ->
            Request.Builder()
                .url("$endpoint/v1internal:fetchAvailableModels")
                .antigravityHeaders(account.accessToken)
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .build()
        }
        if (!outcome.successful) {
            error("Failed to list Gemini models: ${outcome.code} ${outcome.body}")
        }
        mapAvailableModels(outcome.body, json)
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.GeminiOAuth,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        var collected = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()))
        val handler = StreamChunkHandler(params.model)
        streamText(providerSetting, messages, params).collect { chunk ->
            collected = handler.handle(collected, chunk)
        }
        val message = collected.last()
        return TextGenerationResult(
            id = "",
            model = params.model.modelId,
            message = message,
            usage = message.usage,
        )
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.GeminiOAuth,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = callbackFlow {
        val account = repository.acquireAccount(params.model.modelId)
        val requestBody = buildJsonObject {
            put("project", account.projectId)
            put("model", params.model.modelId)
            put(
                "request",
                raiseMaxTokensAboveThinkingBudget(
                    raiseThinkingBudgetToClaudeFloor(
                        stripThinkingConfigForGptOss(
                            params.model.modelId,
                            wire.buildCompletionRequestBody(messages, params, CODE_ASSIST_SAFETY_CATEGORIES)
                        )
                    )
                )
            )
        }
        val requestBodyText = json.encodeToString(requestBody)
        val adapter = GeminiStreamChunkAdapter()
        var lastFailure: Throwable? = null

        // Mirrors GEMINI_GENERATE_ENDPOINTS' fallback rule (see its doc comment): every endpoint
        // but the last gets one attempt and hands off to the next on a transient failure; the
        // last endpoint gets GEMINI_MAX_RETRIES extra attempts with backoff. A retry - whether the
        // next endpoint or another attempt on this one - only ever happens before any chunk has
        // been sent downstream, so a partial reply is never duplicated.
        endpointLoop@ for (index in GEMINI_GENERATE_ENDPOINTS.indices) {
            val endpoint = GEMINI_GENERATE_ENDPOINTS[index]
            val isLastEndpoint = index == GEMINI_GENERATE_ENDPOINTS.lastIndex
            val maxAttempts = if (isLastEndpoint) GEMINI_MAX_RETRIES + 1 else 1
            for (attempt in 0 until maxAttempts) {
                val request = Request.Builder()
                    .url("$endpoint/v1internal:streamGenerateContent?alt=sse")
                    .headers(params.customHeaders.toHeaders())
                    .antigravityHeaders(account.accessToken)
                    .addHeader("Content-Type", "application/json")
                    .addHeader("Accept", "text/event-stream")
                    .post(requestBodyText.toRequestBody(JSON_MEDIA_TYPE))
                    .build()

                when (val outcome = runStreamAttempt(request, adapter, account, params)) {
                    is GeminiStreamAttemptOutcome.Success -> {
                        trySend(adapter.finish())
                        close()
                        break@endpointLoop
                    }

                    is GeminiStreamAttemptOutcome.Failure -> {
                        lastFailure = outcome.cause
                        if (outcome.emitted || !outcome.classification.retryable) {
                            close(outcome.cause)
                            break@endpointLoop
                        }
                        if (attempt < maxAttempts - 1) {
                            delay(resolveGeminiRetryDelayMs(outcome.classification, attempt))
                        }
                        // Otherwise this endpoint is exhausted; fall through to the next one.
                    }
                }
            }
        }
        // Every branch above already closed the channel except the one where every endpoint and
        // every retry was exhausted without a single chunk ever going out; close() is idempotent,
        // so this is a no-op on every other path. The exhausted failure is marked so the
        // generation loop does not run this whole ladder again.
        close(
            lastFailure?.let { me.rerere.ai.util.ProviderRetriesExhaustedException(it.message ?: "Cloud Code Assist request failed", it) }
                ?: IllegalStateException("Cloud Code Assist request failed"),
        )
        // trySend silently drops a delta when the buffer is full, dropping characters mid-reply
        // (#1295), so the buffer must be unbounded - same as the other providers' streamText.
        awaitClose { }
    }.buffer(Channel.UNLIMITED)

    /**
     * Runs one `streamGenerateContent` attempt and reports how it ended. Whether to retry - a
     * different endpoint, another attempt on this one, or not at all - is [streamText]'s call; this
     * function only needs to report whether anything was already sent downstream
     * ([GeminiStreamAttemptOutcome.Failure.emitted]), since that is what makes a retry unsafe.
     */
    private suspend fun ProducerScope<StreamChunk>.runStreamAttempt(
        request: Request,
        adapter: GeminiStreamChunkAdapter,
        account: GeminiAccount,
        params: TextGenerationParams,
    ): GeminiStreamAttemptOutcome = suspendCancellableCoroutine { cont ->
        var emitted = false

        fun resumeOnce(outcome: GeminiStreamAttemptOutcome) {
            if (cont.isActive) cont.resume(outcome)
        }

        val listener = object : EventSourceListener() {
            override fun onEvent(
                eventSource: EventSource,
                id: String?,
                type: String?,
                data: String,
            ) {
                try {
                    // Bound the payload before parsing it: the
                    // HttpBodyLimit caps never see SSE bytes, so one hostile event could be
                    // inflated into a String and a JsonElement tree on the OkHttp thread.
                    if (data.length > me.rerere.ai.provider.stream.MAX_SSE_EVENT_CHARS) {
                        throw java.io.IOException(
                            "SSE event of ${data.length} chars exceeds the per-event limit",
                        )
                    }
                    val payload = json.parseToJsonElement(data).jsonObject
                    payload["error"]?.jsonObject?.let { error ->
                        resumeOnce(
                            GeminiStreamAttemptOutcome.Failure(
                                cause = IllegalStateException(
                                    "Cloud Code Assist error: " +
                                        (error["message"]?.jsonPrimitive?.contentOrNull ?: "unknown")
                                ),
                                emitted = emitted,
                                classification = classifyGeminiError(null, data, json),
                            )
                        )
                        eventSource.cancel()
                        return
                    }
                    // Cloud Code Assist nests the ordinary Gemini payload one level down; a
                    // chunk that carries only bookkeeping has no `response` at all.
                    val inner = payload["response"]?.jsonObject ?: return
                    val reason = inner["promptFeedback"]?.jsonObject
                        ?.get("blockReason")?.jsonPrimitive?.contentOrNull
                    if (reason != null) {
                        resumeOnce(
                            GeminiStreamAttemptOutcome.Failure(
                                // Typed + non-retryable + failover-eligible:
                                // the bare ISE burned the in-place retries and skipped
                                // cross-provider failover (the :ai Google path throws this
                                // already and the loop knows what to do with it).
                                cause = PromptBlockedException(reason),
                                emitted = emitted,
                                classification = GeminiErrorClassification(
                                    status = null,
                                    reason = null,
                                    retryDelayMs = null,
                                    retryable = false,
                                ),
                            )
                        )
                        eventSource.cancel()
                        return
                    }
                    val chunk = wire.parseStreamCandidates(inner, params.model, adapter.toolIds) ?: return
                    adapter.translate(chunk).forEach { streamChunk ->
                        emitted = true
                        trySend(streamChunk).onFailure { e ->
                            Log.w(TAG, "onEvent: chunk dropped (${e?.message})")
                        }
                    }
                } catch (e: Exception) {
                    // An event that cannot be read (malformed, or over the size limit) may have
                    // carried text or a tool call: end the attempt instead of skipping it, so a
                    // reply with a hole in it is never presented as complete.
                    resumeOnce(
                        GeminiStreamAttemptOutcome.Failure(
                            cause = java.io.IOException("unreadable stream event: ${e.message}", e),
                            emitted = emitted,
                            classification = GeminiErrorClassification(
                                status = null,
                                reason = null,
                                retryDelayMs = null,
                                retryable = !emitted,
                            ),
                        )
                    )
                    eventSource.cancel()
                }
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                // The model had said it was done; only the goodbye was lost (as in onClosed). The adapter
                // serves every attempt, so this one must have brought something itself.
                if (emitted && adapter.finished && response?.isSuccessful != false) return resumeOnce(GeminiStreamAttemptOutcome.Success)
                // A 401 that gets here was already refreshed once (withRefreshOnUnauthorized),
                // which marks the account INVALID when the new token is refused too.
                // Read once: resolveStreamFailureCause and classifyGeminiError both want the body,
                // and a Response's body can only be consumed once.
                val detailResult = runCatching { response?.takeUnless { it.isSuccessful }?.let { me.rerere.ai.util.HttpBodyLimit.readCappedString(it, me.rerere.ai.util.HttpBodyLimit.ERROR_BYTES) } }
                val cause = resolveStreamFailureCause(t, response?.code, json) { detailResult.getOrThrow() }
                val classification = classifyGeminiError(response?.code, detailResult.getOrNull(), json)
                resumeOnce(GeminiStreamAttemptOutcome.Failure(cause, emitted, classification))
            }

            override fun onClosed(eventSource: EventSource) {
                // A clean close with NO emitted content was
                // reported as Success: the turn ended with an empty assistant message and no
                // error, so the loop took the success path and the user got silence. Treat it
                // as a retryable transport failure so the in-provider retry (then failover)
                // gets a chance. A close after real output keeps the old behaviour.
                if (!emitted) {
                    resumeOnce(
                        GeminiStreamAttemptOutcome.Failure(
                            cause = java.io.IOException("stream closed before any content arrived"),
                            emitted = false,
                            classification = GeminiErrorClassification(
                                status = null,
                                reason = null,
                                retryDelayMs = null,
                                retryable = true,
                            ),
                        )
                    )
                } else if (!adapter.finished) {
                    // Content arrived but the model never said it was done: the connection was
                    // cut mid-reply. Surface it rather than ending the turn on half an answer.
                    resumeOnce(
                        GeminiStreamAttemptOutcome.Failure(
                            cause = java.io.IOException("stream ended before the model finished its reply"),
                            emitted = true,
                            classification = GeminiErrorClassification(
                                status = null,
                                reason = null,
                                retryDelayMs = null,
                                retryable = false,
                            ),
                        )
                    )
                } else {
                    resumeOnce(GeminiStreamAttemptOutcome.Success)
                }
            }
        }
        val eventSource = EventSources.createFactory(client.withRefreshOnUnauthorized(account).withSseEventCap()).newEventSource(request, listener)
        cont.invokeOnCancellation { eventSource.cancel() }
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> {
        error("Image generation is not supported by the Gemini OAuth provider")
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }
}

private const val TAG = "GeminiProvider"

/** How one [GeminiProvider.streamText] attempt against a single endpoint ended. */
private sealed interface GeminiStreamAttemptOutcome {
    data object Success : GeminiStreamAttemptOutcome
    data class Failure(
        val cause: Throwable,
        val emitted: Boolean,
        val classification: GeminiErrorClassification,
    ) : GeminiStreamAttemptOutcome
}

/**
 * Adapts [GoogleProvider.parseStreamCandidates]'s legacy [MessageChunk] shape (see that
 * function's doc for why it still exists) onto the app-wide [StreamChunk] event stream, so this
 * provider can keep consuming Cloud Code Assist's per-event candidate parsing while still
 * implementing the current [Provider] interface.
 *
 * Mirrors the merge rules the removed `List<UIMessage>.handleMessageChunk` used to apply: a part
 * joins the previous part of the same kind, or starts a new one - just expressed as
 * Start/Delta/End events instead of an eagerly merged [UIMessage]. One instance is stateful for
 * exactly one stream and must not be reused across calls.
 */
internal class GeminiStreamChunkAdapter {
    private enum class OpenKind { TEXT, REASONING, IMAGE }

    /**
     * Ids for calls the stream sends without one. Shared by every event of the stream: the wire
     * parses each event separately, and a tracker per event gave every event the same first id.
     */
    val toolIds = me.rerere.ai.provider.providers.google.GeminiToolCallIds()

    private var openKind: OpenKind? = null
    private var openId: String = ""
    private var nextId = 0

    /** Last emitted args payload per tool id (C12 replace-vs-append). */
    private val lastArgsByToolId = mutableMapOf<String, String>()

    /**
     * Ids are stable now (see [geminiToolCallId]), so a call that
     * spans several events must start once and then only carry argument deltas.
     */
    private val startedToolIds = mutableSetOf<String>()

    /** The model's terminal reason, surfaced on [finish]. */
    private var lastFinishReason: String? = null

    /** The model said it was done; a stream that closes before this was cut off. */
    val finished: Boolean get() = lastFinishReason != null

    private fun startNew(kind: OpenKind): String {
        openKind = kind
        openId = "gemini-${nextId++}"
        return openId
    }

    fun translate(chunk: MessageChunk): List<StreamChunk> {
        val out = mutableListOf<StreamChunk>()
        val choice = chunk.choices.getOrNull(0)
        // Gemini reports why it stopped (STOP / MAX_TOKENS /
        // SAFETY / RECITATION). It was decoded and dropped, so a MAX_TOKENS cut looked like a
        // natural end. Remember it and surface it on finish().
        choice?.finishReason?.takeIf { it.isNotBlank() }?.let { lastFinishReason = it }
        val delta = choice?.delta ?: choice?.message
        if (delta != null) {
            // Google never sends an explicit "thought finished" signal; infer it the same way
            // the removed merge logic did - a delta with no reasoning part at all closes
            // whatever reasoning run is currently open.
            val hasReasoning = delta.parts.any { it is UIMessagePart.Reasoning }
            if (openKind == OpenKind.REASONING && !hasReasoning && delta.parts.isNotEmpty()) {
                out += StreamChunk.ReasoningEnd(openId)
                openKind = null
            }
            delta.parts.forEach { part ->
                when (part) {
                    is UIMessagePart.Text -> {
                        if (part.text.isNotEmpty()) {
                            val id = if (openKind == OpenKind.TEXT) openId else startNew(OpenKind.TEXT)
                            out += StreamChunk.TextDelta(id, part.text)
                        }
                    }

                    is UIMessagePart.Reasoning -> {
                        if (part.reasoning.isNotEmpty() || part.metadata != null) {
                            val id =
                                if (openKind == OpenKind.REASONING) openId else startNew(OpenKind.REASONING)
                            out += StreamChunk.ReasoningDelta(
                                id = id,
                                text = part.reasoning,
                                metadata = part.metadata,
                            )
                        }
                    }

                    is UIMessagePart.Image -> {
                        val isNew = openKind != OpenKind.IMAGE
                        val id = if (isNew) startNew(OpenKind.IMAGE) else openId
                        // parseMessagePart already builds a full data URL; StreamChunk.ImageSnapshot
                        // wants just the base64 payload and re-attaches its own prefix.
                        val base64 = part.url.substringAfter(',', part.url)
                        out += StreamChunk.ImageSnapshot(id = id, data = base64, metadata = part.metadata)
                    }

                    is UIMessagePart.Tool -> {
                        // A call may span several events now that
                        // its id is stable; Start once, then carry only the argument deltas.
                        openKind = null
                        if (startedToolIds.add(part.toolCallId)) {
                            out += StreamChunk.ToolCallStart(
                                id = part.toolCallId,
                                toolName = part.toolName,
                                metadata = part.metadata,
                            )
                        }
                        // Port the C12 replace heuristic: CCA re-sends
                        // cumulative args, and a complete JSON OBJECT payload arriving after
                        // prior args REPLACES them instead of concatenating a second object
                        // (scalars like "5" parse standalone and must stay on the append
                        // path, as the decoder does).
                        val previous = lastArgsByToolId[part.toolCallId].orEmpty()
                        val incomingComplete = part.input.isNotBlank() && runCatching {
                            Json.parseToJsonElement(part.input)
                        }.getOrNull() is JsonObject
                        // The same object again replaces too: appending it made two objects in a row.
                        val replace = incomingComplete && previous.isNotEmpty()
                        lastArgsByToolId[part.toolCallId] = if (replace) part.input else previous + part.input
                        out += StreamChunk.ToolCallDelta(
                            id = part.toolCallId,
                            inputDelta = part.input,
                            metadata = part.metadata,
                            replace = replace,
                        )
                    }

                    else -> Log.w(TAG, "translate: unsupported delta part $part")
                }
            }
            if (delta.annotations.isNotEmpty()) {
                out += StreamChunk.Annotations(delta.annotations)
            }
        }
        chunk.usage?.let { out += StreamChunk.Usage(it) }
        return out
    }

    /** Sent once, right before the underlying event source closes normally. */
    fun finish(): StreamChunk = StreamChunk.Finish(finishReason = lastFinishReason)
}

// Errors are small; this only bounds a pathological body. Caps the rendered error detail appended
// to the thrown message.
private const val ERROR_DETAIL_LOG_LIMIT = 2000

private fun parseErrorMessage(body: String?, json: Json): String? {
    if (body.isNullOrBlank()) return null
    return runCatching {
        val error = json.parseToJsonElement(body).jsonObject["error"]?.jsonObject
        val message = error?.get("message")?.jsonPrimitive?.contentOrNull ?: return null
        val code = error["code"]?.jsonPrimitive?.intOrNull
        val prefix = if (code != null) "Cloud Code Assist error ($code): $message" else message
        prefix + formatErrorDetail(error).take(ERROR_DETAIL_LOG_LIMIT)
    }.getOrNull()
}

// gemini-3.1-pro-high is advertised by fetchAvailableModels but Antigravity's
// v1internal streamGenerateContent endpoint rejects it as a model name at every
// reasoning level (400, no fieldViolations to name the field). Confirmed on-device
// 2026-08-12 and independently by five other projects; gemini-3.1-pro-low works fine on
// the same endpoint, so this is scoped to the exact id rather than a `-high` suffix rule
// (other suffixed models work). Re-test and drop this once upstream fixes it.
//
// internal rather than private: PreferencesStore's GeminiOAuth normalization branch also
// filters on this set, to evict copies already persisted from before this filter existed.
internal val DENIED_MODEL_IDS = setOf("gemini-3.1-pro-high")

/**
 * Parses the `fetchAvailableModels` response body's `models` object into the list of [Model]s the
 * provider offers, filtering out internal-only entries and [DENIED_MODEL_IDS]. An absent or empty
 * `models` object yields an empty list.
 */
private fun mapAvailableModels(body: String, json: Json): List<Model> {
    val models = json.parseToJsonElement(body).jsonObject["models"]?.jsonObject
        ?: return emptyList()
    return models.mapNotNull { (modelId, element) ->
        val item = element as? JsonObject ?: return@mapNotNull null
        if (item["isInternal"]?.jsonPrimitive?.booleanOrNull == true) return@mapNotNull null
        if (modelId in DENIED_MODEL_IDS) return@mapNotNull null
        val supportsImages = item["supportsImages"]?.jsonPrimitive?.booleanOrNull == true
        Model(
            modelId = modelId,
            displayName = item["displayName"]?.jsonPrimitive?.contentOrNull ?: modelId,
            inputModalities = if (supportsImages) {
                listOf(Modality.TEXT, Modality.IMAGE)
            } else {
                listOf(Modality.TEXT)
            },
            abilities = buildList {
                add(ModelAbility.TOOL)
                if (item["supportsThinking"]?.jsonPrimitive?.booleanOrNull == true &&
                    !isGptOssModelId(modelId)
                ) {
                    add(ModelAbility.REASONING)
                }
            },
        )
    }
}

/**
 * Renders `error.status` and a flattened `error.details[]` for appending after the existing
 * `Cloud Code Assist error (code): message` prefix. `BadRequest` detail entries surface each
 * `fieldViolations[]` entry's `field` and `description` - that is the whole point, since that is
 * where Google names the invalid argument. Other detail entries render as their `@type` plus
 * whatever scalar fields they carry. Any unexpected shape (wrong types, missing keys) is skipped
 * rather than thrown, so a malformed body degrades to just the prefix.
 */
private fun formatErrorDetail(error: JsonObject): String {
    val status = (error["status"] as? JsonPrimitive)?.contentOrNull
    val details = (error["details"] as? JsonArray)
        ?.mapNotNull { it as? JsonObject }
        ?.mapNotNull(::formatDetailEntry)
        .orEmpty()
    val parts = buildList {
        status?.let { add("status=$it") }
        addAll(details)
    }
    if (parts.isEmpty()) return ""
    return " (" + parts.joinToString("; ") + ")"
}

private fun formatDetailEntry(entry: JsonObject): String? {
    val violations = (entry["fieldViolations"] as? JsonArray)
        ?.mapNotNull { it as? JsonObject }
        ?.mapNotNull { violation ->
            val field = (violation["field"] as? JsonPrimitive)?.contentOrNull
            val description = (violation["description"] as? JsonPrimitive)?.contentOrNull
            if (field == null && description == null) {
                null
            } else {
                "field=${field ?: "unknown"}, description=${description ?: "unknown"}"
            }
        }
    if (!violations.isNullOrEmpty()) {
        return violations.joinToString("; ")
    }
    val type = (entry["@type"] as? JsonPrimitive)?.contentOrNull
    val scalars = entry.entries
        .filter { it.key != "@type" && it.key != "fieldViolations" }
        .mapNotNull { (key, value) -> (value as? JsonPrimitive)?.contentOrNull?.let { "$key=$it" } }
    if (type == null && scalars.isEmpty()) return null
    return buildString {
        append(type ?: "unknown detail type")
        if (scalars.isNotEmpty()) {
            append(": ")
            append(scalars.joinToString(", "))
        }
    }
}

/**
 * Resolves what a `streamText` [EventSourceListener.onFailure] should close the SSE producer
 * with. Reading the error body ([readDetail], normally a capped body read) or parsing it
 * ([parseErrorMessage]) can itself throw - e.g. a truncated or aborted body - and OkHttp never
 * re-dispatches a signalled callback, so letting that escape here would strand the producer and
 * the collector would wait forever. Catching it and falling back to the underlying throwable (or
 * the read failure itself) guarantees the caller always has a cause to close with.
 */
private fun resolveStreamFailureCause(
    t: Throwable?,
    responseCode: Int?,
    json: Json,
    readDetail: () -> String?,
): Throwable {
    return try {
        val detail = readDetail()
        t ?: HttpException(
            parseErrorMessage(detail, json)
                ?: "Cloud Code Assist request failed: $responseCode $detail",
            statusCode = responseCode,
        )
    } catch (e: Throwable) {
        // android.util.Log is unmocked in JVM unit tests (throws instead of logging), so this
        // testable top-level function uses the Logging facade the rest of :app already relies on
        // for exactly that reason (e.g. ChatService.kt) rather than android.util.Log.
        Logging.log(TAG, "onFailure: failed to read error body, detail lost: ${e.javaClass.simpleName}: ${e.message}")
        t ?: e
    }
}

/**
 * Code Assist rejects any `thinkingConfig` for GPT-OSS with `INVALID_ARGUMENT` (verified on
 * device 2026-09-24); the model still reasons internally. Matched case-insensitively since
 * Code Assist ids aren't guaranteed to be lowercase. Shared by [mapAvailableModels] (which keeps
 * newly imported GPT-OSS models off [ModelAbility.REASONING]) and [stripThinkingConfigForGptOss]
 * (which covers models already imported with reasoning ticked before this filter existed).
 */
internal fun isGptOssModelId(modelId: String): Boolean =
    modelId.contains("gpt-oss", ignoreCase = true)

/**
 * Strips `generationConfig.thinkingConfig` for GPT-OSS models (see [isGptOssModelId]) before
 * [raiseThinkingBudgetToClaudeFloor] and [raiseMaxTokensAboveThinkingBudget] run, so those
 * Claude-only raisers see no thinking config and are no-ops here.
 */
private fun stripThinkingConfigForGptOss(modelId: String, request: JsonObject): JsonObject {
    if (!isGptOssModelId(modelId)) return request
    val config = request["generationConfig"] as? JsonObject ?: return request
    if ("thinkingConfig" !in config) return request
    return JsonObject(request + ("generationConfig" to JsonObject(config - "thinkingConfig")))
}

/**
 * Raise a thinking budget below Claude's floor up to that floor.
 *
 * Code Assist fronts Anthropic models as well as Gemini, and Anthropic rejects any request whose
 * thinking budget is under 1024 tokens. Gemini's own reasoning levels can ask for less (e.g.
 * [me.rerere.ai.core.ReasoningLevel.LOW] is 1000), so anything in 1..1023 is raised here; `0`
 * (reasoning off) and budgets already at or above the floor are left untouched, as is the
 * `thinkingLevel` string used by Gemini-3 models. Must run before
 * [raiseMaxTokensAboveThinkingBudget] so that function sees the clamped budget.
 */
private fun raiseThinkingBudgetToClaudeFloor(request: JsonObject): JsonObject {
    val config = request["generationConfig"] as? JsonObject ?: return request
    val thinkingConfig = config["thinkingConfig"] as? JsonObject ?: return request
    val budget = thinkingConfig["thinkingBudget"]?.jsonPrimitive?.intOrNull ?: return request
    if (budget !in 1..1023) return request
    val raisedThinkingConfig = JsonObject(
        thinkingConfig + ("thinkingBudget" to JsonPrimitive(CLAUDE_MIN_THINKING_BUDGET))
    )
    return JsonObject(request + ("generationConfig" to JsonObject(
        config + ("thinkingConfig" to raisedThinkingConfig)
    )))
}

// Anthropic's floor for `thinking.budget_tokens` on Claude models fronted by Code Assist.
private const val CLAUDE_MIN_THINKING_BUDGET = 1024

/**
 * Guarantee `maxOutputTokens` sits above the thinking budget.
 *
 * Code Assist fronts Anthropic models as well as Gemini, and those reject any request whose
 * thinking budget is not strictly below `max_tokens`. Gemini itself has no such rule, so the
 * shared wire builder does not enforce it and the ceiling is raised here instead. Leaving
 * `maxOutputTokens` unset is not safe either: the backend then applies a default that a high
 * reasoning level overshoots.
 */
private fun raiseMaxTokensAboveThinkingBudget(request: JsonObject): JsonObject {
    val config = request["generationConfig"] as? JsonObject ?: return request
    val budget = (config["thinkingConfig"] as? JsonObject)
        ?.get("thinkingBudget")?.jsonPrimitive?.intOrNull ?: return request
    if (budget <= 0) return request
    val maxTokens = config["maxOutputTokens"]?.jsonPrimitive?.intOrNull
    if (maxTokens != null && maxTokens > budget) return request
    val raised = JsonObject(
        config + ("maxOutputTokens" to JsonPrimitive(budget + THINKING_ANSWER_HEADROOM))
    )
    return JsonObject(request + ("generationConfig" to raised))
}

// Room for the answer itself once the thinking budget is spent.
private const val THINKING_ANSWER_HEADROOM = 8192

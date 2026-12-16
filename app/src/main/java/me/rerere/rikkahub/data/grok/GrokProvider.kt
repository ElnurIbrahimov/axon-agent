package me.rerere.rikkahub.data.grok

import me.rerere.ai.util.awaitCredentialSafe

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.ImageAspectRatio
import me.rerere.common.net.withEgressGuard
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.common.http.await
import me.rerere.common.http.bytesWithin
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.asResponseBody
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * A generated-image URL is third-party input, so it must be https before
 * it is dereferenced. The address policy itself lives in `withEgressGuard()`
 * (common/.../net/PrivateAddressGuard.kt), which owns the loopback/link-local/RFC1918 rejection and the
 * per-redirect-hop check; this only pins the transport.
 */
internal fun requireHttpsImageUrl(url: String) {
    require(url.startsWith("https://")) { "Generated image URL must be https" }
}

class GrokProvider(
    private val client: OkHttpClient,
    private val repository: GrokAccountRepository,
    private val json: Json,
    /** Context-backed roulette (see CodexProvider); default keeps tests valid. */
    private val keyRoulette: me.rerere.ai.util.KeyRoulette = me.rerere.ai.util.KeyRoulette.default(),
) : Provider<ProviderSetting.Grok> {

    override suspend fun listModels(providerSetting: ProviderSetting.Grok): List<Model> =
        withContext(Dispatchers.IO) {
            val account = repository.acquireAccount()
            val request = Request.Builder()
                .url("$API_BASE/models")
                .grokHeaders(account)
                .get()
                .build()
            val response = client.awaitCredentialSafe(request)
            if (!response.isSuccessful) {
                if (response.code == 401) repository.markInvalid(account.id)
                error("Failed to get Grok models: ${response.code} ${me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.ERROR_BYTES)}")
            }
            val models = json.parseToJsonElement(me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.LIST_BYTES))
                .jsonObject["data"]?.jsonArray
                ?: return@withContext emptyList()
            models.mapNotNull { element ->
                val item = element.jsonObject
                val id = item["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                // xAI's /models already lists the Grok Imagine image models next to the chat
                // models. Tag the image-generation ones as ModelType.IMAGE so they appear in the
                // image-generation picker (which filters strictly by ModelType.IMAGE), the same
                // way an image-capable OpenRouter model does. Classified by name off the live
                // list, so new Imagine image releases surface automatically with no pinned list.
                if (isGrokImageModel(id)) {
                    Model(
                        modelId = id,
                        displayName = id,
                        type = ModelType.IMAGE,
                        inputModalities = listOf(Modality.TEXT),
                        outputModalities = listOf(Modality.IMAGE),
                    )
                } else {
                    Model(
                        modelId = id,
                        displayName = id,
                        inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                        abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                    )
                }
            }
        }

    override suspend fun generateText(
        providerSetting: ProviderSetting.Grok,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        val account = repository.acquireAccount()
        return responseApiFor(account).generateText(
            providerSetting = syntheticSetting(providerSetting, account),
            messages = messages,
            params = withGrokParams(params, account),
        )
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.Grok,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> {
        val account = repository.acquireAccount()
        return responseApiFor(account).streamText(
            providerSetting = syntheticSetting(providerSetting, account),
            messages = messages,
            params = withGrokParams(params, account),
        )
    }

    // apiKey = the account's own OAuth token, so ResponseAPI's normal "Authorization: Bearer
    // <apiKey>" header lands on exactly the token grokHeaders used to set by hand.
    private fun syntheticSetting(providerSetting: ProviderSetting.Grok, account: GrokAccount) =
        ProviderSetting.OpenAI(
            id = providerSetting.id,
            enabled = providerSetting.enabled,
            name = providerSetting.name,
            models = providerSetting.models,
            baseUrl = API_BASE,
            apiKey = account.accessToken,
            useResponseApi = true,
        )

    private fun withGrokParams(params: TextGenerationParams, account: GrokAccount): TextGenerationParams {
        val reasoningEffort = params.model.abilities
            .takeIf { it.contains(ModelAbility.REASONING) }
            ?.let { grokReasoningEffort(params.reasoningLevel) }
        return params.copy(
            customHeaders = params.customHeaders + CustomHeader("User-Agent", GrokOAuthManager.USER_AGENT),
            customBody = params.customBody + listOfNotNull(
                reasoningEffort?.let { effort ->
                    CustomBody(
                        key = "reasoning",
                        value = buildJsonObject { put("effort", effort) },
                    )
                },
            ),
        )
    }

    /**
     * One 401 used to mark the account INVALID for good, though xAI can refuse an access token
     * before it expires. A 401 now refreshes the token once and resends the request; the account
     * becomes INVALID only when the refresh token is refused (the repository decides) or the
     * resent request is refused again.
     */
    private fun refreshOnUnauthorized(account: GrokAccount) = okhttp3.Interceptor { chain ->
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

    /**
     * Wraps [client] with the account's 401 refresh ([refreshOnUnauthorized]). Also patches a
     * missing Content-Type so OkHttp's SSE factory recognizes the stream - some xAI backend
     * responses omit it.
     */
    private fun responseApiFor(account: GrokAccount): ResponseAPI {
        val accountAwareClient = client.newBuilder()
            .apply { interceptors().add(0, refreshOnUnauthorized(account)) }
            .addNetworkInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (response.isSuccessful && response.header("Content-Type") == null) {
                    val body = response.body
                    response.newBuilder()
                        .header("Content-Type", "text/event-stream")
                        .body(
                            body.source().asResponseBody(
                                contentType = "text/event-stream".toMediaType(),
                                contentLength = body.contentLength(),
                            )
                        )
                        .build()
                } else {
                    response
                }
            }
            .build()
        return ResponseAPI(accountAwareClient, keyRoulette = keyRoulette)
    }

    // xAI's Grok Imagine image generation is OpenAI-compatible: a single POST to
    // /v1/images/generations, authenticated with the same subscription OAuth token used for chat.
    // Unlike OpenAI it takes aspect_ratio + resolution rather than a pixel size string.
    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> = flow {
        val account = repository.acquireAccount()
        val body = buildJsonObject {
            put("model", params.model.modelId)
            put("prompt", params.prompt)
            put("aspect_ratio", grokImageAspectRatio(params.aspectRatio))
            put("resolution", GROK_IMAGE_RESOLUTION)
            put("n", params.numOfImages.coerceIn(1, 10))
            // Ask for base64 directly; grok-imagine's default URLs are short-lived (imgen.x.ai
            // temp URLs that 404 within minutes). parseGrokImageResponse still falls back to
            // downloading a url if a model ignores this.
            put("response_format", "b64_json")
        }
        val request = Request.Builder()
            .url("$API_BASE/images/generations")
            .grokHeaders(account)
            .addHeader("Content-Type", "application/json")
            .post(json.encodeToString(body).toRequestBody("application/json".toMediaType()))
            .build()
        val items = withContext(Dispatchers.IO) {
            val response = client.newCall(request).await()
            if (!response.isSuccessful) {
                if (response.code == 401) repository.markInvalid(account.id)
                error("Failed to generate image: ${response.code} ${me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.ERROR_BYTES)}")
            }
            // Up to 10 base64 images in one reply: read at the per-image limit, not the 8 MB chat one.
            val limit = me.rerere.ai.util.HttpBodyLimit.imageBytes(params.numOfImages)
            val bodyStr = me.rerere.ai.util.HttpBodyLimit.readWithinOrNull(response, limit)
                ?: error("The image response is too large (over ${limit / (1024 * 1024)} MB).")
            parseGrokImageResponse(bodyStr)
        }
        items.forEach { emit(it) }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun parseGrokImageResponse(bodyStr: String): List<ImageGenerationItem> {
        val data = json.parseToJsonElement(bodyStr).jsonObject["data"]?.jsonArray
            ?: error("No data in Grok image response")
        return data.map { element ->
            val obj = element.jsonObject
            val b64 = obj["b64_json"]?.jsonPrimitive?.contentOrNull
            if (b64 != null) {
                ImageGenerationItem(data = b64, mimeType = "image/png")
            } else {
                // grok-imagine returns short-lived imgen.x.ai URLs that 404 within minutes, so
                // materialise the bytes immediately rather than handing the URL downstream.
                val url = obj["url"]?.jsonPrimitive?.contentOrNull
                    ?: error("Grok image response had neither b64_json nor url")
                downloadImageAsBase64(url)
            }
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun downloadImageAsBase64(url: String): ImageGenerationItem =
        withContext(Dispatchers.IO) {
            // This URL comes from the provider's JSON response, i.e. from
            // a third party. It used to be fetched with the shared client (redirects on, no
            // address check), so a hostile or compromised endpoint could return
            // url=http://169.254.169.254/... or a LAN admin URL and have the phone GET it, with
            // the bytes handed back as an "image" (blind SSRF). Route it through the same egress
            // guard web_fetch/research use - it blocks loopback, link-local (incl. the cloud
            // metadata address), RFC1918/CGNAT/ULA and checks every redirect hop - and cap the
            // body so a hostile endpoint cannot OOM us with a multi-gigabyte "image".
            requireHttpsImageUrl(url)
            val guarded = client.withEgressGuard(callTimeoutMs = 120_000L)
            // Closed on every way out, the refusals included.
            guarded.newCall(Request.Builder().url(url).get().build()).await().use { response ->
                if (!response.isSuccessful) {
                    error("Failed to download generated image: ${response.code}")
                }
                val respBody = response.body
                val declared = respBody.contentLength()
                if (declared > MAX_IMAGE_BYTES) {
                    error("Generated image is too large: $declared bytes (max $MAX_IMAGE_BYTES)")
                }
                val bytes = respBody.bytesWithin(MAX_IMAGE_BYTES)
                    ?: error("Generated image is too large (max $MAX_IMAGE_BYTES bytes)")
                val mimeType = respBody.contentType()?.toString() ?: "image/png"
                ImageGenerationItem(data = Base64.encode(bytes), mimeType = mimeType)
            }
        }

    private fun Request.Builder.grokHeaders(account: GrokAccount): Request.Builder {
        return header("Authorization", "Bearer ${account.accessToken}")
            .header("User-Agent", GrokOAuthManager.USER_AGENT)
    }

    private companion object {
        const val API_BASE = "https://api.x.ai/v1"

        // Default output resolution for Grok Imagine image generation ("1k" or "2k").
        const val GROK_IMAGE_RESOLUTION = "1k"

        /** Hard ceiling on a downloaded "image" body (32 MiB). */
        const val MAX_IMAGE_BYTES = 32L * 1024 * 1024
    }
}

// The Grok Imagine image-generation models are listed by /models under the "*image*" family
// (e.g. grok-imagine-image, grok-imagine-image-quality). "grok-imagine-video" has no "image"
// substring, so the video-generation models are naturally excluded.
internal fun isGrokImageModel(id: String): Boolean = id.contains("image", ignoreCase = true)

internal fun grokImageAspectRatio(ratio: ImageAspectRatio): String = when (ratio) {
    ImageAspectRatio.SQUARE -> "1:1"
    ImageAspectRatio.LANDSCAPE -> "16:9"
    ImageAspectRatio.PORTRAIT -> "9:16"
}

internal fun grokReasoningEffort(level: ReasoningLevel): String? {
    return when (level) {
        ReasoningLevel.AUTO -> null
        ReasoningLevel.OFF -> null
        ReasoningLevel.LOW -> "low"
        ReasoningLevel.MEDIUM -> "medium"
        ReasoningLevel.HIGH -> "high"
        ReasoningLevel.XHIGH -> "high"
        ReasoningLevel.MAX -> "high"
    }
}

package me.rerere.videogen.image

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.videogen.media.MediaBytes
import me.rerere.videogen.media.MediaGenerationException
import me.rerere.videogen.media.asObject
import me.rerere.videogen.media.download
import me.rerere.videogen.media.isOnHost
import me.rerere.videogen.media.mediaBytes
import me.rerere.videogen.media.mediaJson
import me.rerere.videogen.media.mimeFor
import me.rerere.videogen.media.text
import me.rerere.videogen.provider.providers.postJson
import okhttp3.HttpUrl
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The three shapes the generate_image tool offers. */
enum class ImageShape { SQUARE, LANDSCAPE, PORTRAIT }

/**
 * A dedicated image service, as an alternative to an image-capable chat model. Each one is
 * called with its documented request; [model] is the vendor's model id (or endpoint name).
 */
sealed class ImageGenerationProviderSetting {
    abstract val apiKey: String
    abstract val model: String

    /** Black Forest Labs: `POST https://api.bfl.ai/v1/<model>`, then poll. Docs: docs.bfl.ai */
    data class Flux(override val apiKey: String, override val model: String = "flux-2-pro-preview") : ImageGenerationProviderSetting()

    /** Ideogram: multipart `POST /v2/image/generate/<model>`, answers with URLs. Docs: developer.ideogram.ai */
    data class Ideogram(override val apiKey: String, override val model: String = "ideogram-3") : ImageGenerationProviderSetting()

    /** Recraft: `POST https://external.api.recraft.ai/v1/images/generations`. Docs: recraft.ai/docs */
    data class Recraft(override val apiKey: String, override val model: String = "recraftv4_1") : ImageGenerationProviderSetting()

    /** Stability AI: multipart `POST /v2beta/stable-image/generate/<model>` (ultra, core, sd3). Docs: docs.stability.ai */
    data class Stability(override val apiKey: String, override val model: String = "ultra") : ImageGenerationProviderSetting()

    /** fal: any model id on the queue API (`https://queue.fal.run/<model>`). Docs: fal.ai/docs */
    data class Fal(override val apiKey: String, override val model: String = "fal-ai/flux/schnell") : ImageGenerationProviderSetting()

    /** Replicate: any official model as `owner/name`, predictions API. Docs: replicate.com/docs */
    data class Replicate(override val apiKey: String, override val model: String = "black-forest-labs/flux-schnell") : ImageGenerationProviderSetting()
}

/** The vendor's name, for gallery rows and tool results. */
val ImageGenerationProviderSetting.vendor: String
    get() = when (this) {
        is ImageGenerationProviderSetting.Flux -> "FLUX"
        is ImageGenerationProviderSetting.Ideogram -> "Ideogram"
        is ImageGenerationProviderSetting.Recraft -> "Recraft"
        is ImageGenerationProviderSetting.Stability -> "Stability AI"
        is ImageGenerationProviderSetting.Fal -> "fal"
        is ImageGenerationProviderSetting.Replicate -> "Replicate"
    }

/** The input field an edit-capable model takes its source images in, and whether it takes a list. */
data class ImageEditField(val name: String, val list: Boolean)

/**
 * How this service's model takes source images for an edit, as each model's docs name it; null
 * when it takes none (an edit there says so). Source images go as base64 data URIs, which fal
 * ("You can pass a Base64 data URI as a file input") and Replicate (input files) both accept.
 * - fal `.../edit` models (nano-banana/edit, seedream/v4/edit): `image_urls`, a list.
 * - fal Kontext (flux-pro/kontext): `image_url`, one image.
 * - Replicate google/nano-banana: `image_input`, a list; black-forest-labs/flux-kontext-*: `input_image`.
 */
fun ImageGenerationProviderSetting.editField(): ImageEditField? {
    val id = model.trim().trim('/').lowercase()
    return when (this) {
        is ImageGenerationProviderSetting.Fal -> falEditModel(id)?.let { edit ->
            if ("kontext" in edit) ImageEditField("image_url", list = false) else ImageEditField("image_urls", list = true)
        }
        is ImageGenerationProviderSetting.Replicate -> when {
            id.startsWith("google/nano-banana") -> ImageEditField("image_input", list = true)
            id.startsWith("black-forest-labs/flux-kontext") -> ImageEditField("input_image", list = false)
            else -> null
        }
        else -> null
    }
}

/**
 * The fal endpoint that makes a new image for [model]: a known edit model's text-to-image sibling
 * ([FAL_EDIT_SIBLINGS]) or Kontext's, else the model itself. From fal's model pages:
 * fal-ai/nano-banana and …/nano-banana/edit, fal-ai/nano-banana-pro and …/nano-banana-pro/edit,
 * fal-ai/bytedance/seedream/v4/text-to-image and
 * …/v4/edit, fal-ai/flux-pro/kontext/text-to-image and …/flux-pro/kontext.
 */
fun falGenerateModel(model: String): String {
    val id = model.trim().trim('/')
    return FAL_GENERATE_SIBLINGS[id]
        ?: if ("kontext" in id && !id.endsWith("/text-to-image")) "$id/text-to-image" else id
}

/**
 * The fal endpoint that edits for [model]: the model itself when it is an edit model (…/edit,
 * Kontext), its documented edit sibling when it is a text-to-image one in [FAL_EDIT_SIBLINGS],
 * else null (it can't edit; the chat model edits instead).
 */
fun falEditModel(model: String): String? {
    val id = model.trim().trim('/')
    return when {
        id.endsWith("/edit") -> id
        "kontext" in id && id.endsWith("/text-to-image") -> id.removeSuffix("/text-to-image")
        "kontext" in id -> id
        else -> FAL_EDIT_SIBLINGS[id]
    }
}

/**
 * Text-to-image fal models and their edit endpoints, each pair confirmed on fal's own model pages;
 * nothing is guessed from a path's shape (fal-ai/recraft/v3/text-to-image has no …/v3/edit).
 */
private val FAL_EDIT_SIBLINGS = mapOf(
    "fal-ai/nano-banana" to "fal-ai/nano-banana/edit",
    "fal-ai/nano-banana-pro" to "fal-ai/nano-banana-pro/edit",
    "fal-ai/bytedance/seedream/v4/text-to-image" to "fal-ai/bytedance/seedream/v4/edit",
    "fal-ai/bytedance/seedream/v4.5/text-to-image" to "fal-ai/bytedance/seedream/v4.5/edit",
)

/** The same pairs the other way: an edit model's text-to-image sibling. */
private val FAL_GENERATE_SIBLINGS = FAL_EDIT_SIBLINGS.entries.associate { (generate, edit) -> edit to generate }

/** [image] as a base64 data URI. */
internal fun dataUri(image: MediaBytes): String =
    "data:${image.mimeType.ifBlank { "image/png" }};base64,${java.util.Base64.getEncoder().encodeToString(image.bytes)}"

/** The source images in [field]: every one for a list field, the first for a single one. */
private fun kotlinx.serialization.json.JsonObjectBuilder.putSources(field: ImageEditField, sources: List<MediaBytes>) {
    if (field.list) {
        put(field.name, JsonArray(sources.map { JsonPrimitive(dataUri(it)) }))
    } else {
        put(field.name, dataUri(sources.first()))
    }
}

/** Where a submitted job stands. */
internal sealed interface JobState {
    data object Waiting : JobState
    data class Done(val urls: List<String>) : JobState
    data class Failed(val reason: String) : JobState
}

/** Generates images with a dedicated image service; polls the services that queue. */
class ImageGenerationManager(
    private val client: OkHttpClient,
    private val pollInterval: Duration = 2.seconds,
    private val timeout: Duration = 4.minutes,
) {
    suspend fun generate(
        setting: ImageGenerationProviderSetting,
        prompt: String,
        shape: ImageShape,
        count: Int,
    ): List<MediaBytes> = withTimeout(timeout) {
        val n = count.coerceIn(1, 4)
        when (setting) {
            is ImageGenerationProviderSetting.Flux -> List(n) { flux(setting, prompt, shape) }
            is ImageGenerationProviderSetting.Stability -> List(n) {
                client.mediaBytes(stabilityRequest(setting, prompt, shape), "Stability AI").let {
                    MediaBytes(it.bytes, mimeFor(it.mimeType, fallback = "image/png"))
                }
            }
            is ImageGenerationProviderSetting.Ideogram ->
                downloadAll(ideogramUrls(client.mediaJson(ideogramRequest(setting, prompt, shape, n), "Ideogram")), "Ideogram")
            is ImageGenerationProviderSetting.Recraft ->
                downloadAll(dataUrls(client.mediaJson(recraftRequest(setting, prompt, shape, n), "Recraft")), "Recraft")
            is ImageGenerationProviderSetting.Fal -> falQueue(setting, falRequest(setting, prompt, shape, n))
            is ImageGenerationProviderSetting.Replicate -> replicatePredict(setting, replicateRequest(setting, prompt, shape, n))
        }
    }

    /** Edits [sources] with an edit-capable fal or Replicate model ([editField]); any other refuses. */
    suspend fun edit(
        setting: ImageGenerationProviderSetting,
        prompt: String,
        shape: ImageShape,
        count: Int,
        sources: List<MediaBytes>,
    ): List<MediaBytes> = withTimeout(timeout) {
        val field = setting.editField()
            ?: throw MediaGenerationException(setting.vendor, null, "${setting.model} can't edit images. Pick an edit model (for example fal-ai/nano-banana/edit) or use the chat image model.")
        if (sources.isEmpty()) throw MediaGenerationException(setting.vendor, null, "no source image")
        val n = count.coerceIn(1, 4)
        when (setting) {
            is ImageGenerationProviderSetting.Fal -> falQueue(setting, falEditRequest(setting, field, prompt, n, sources))
            is ImageGenerationProviderSetting.Replicate -> replicatePredict(setting, replicateEditRequest(setting, field, prompt, shape, sources))
            else -> throw MediaGenerationException(setting.vendor, null, "${setting.vendor} can't edit images")
        }
    }

    private suspend fun downloadAll(urls: List<String>, provider: String): List<MediaBytes> {
        if (urls.isEmpty()) throw MediaGenerationException(provider, null, "no image came back (the safety filter may have removed it)")
        return urls.map { url -> client.download(url, provider).let { MediaBytes(it.bytes, mimeFor(it.mimeType, url, "image/png")) } }
    }

    private suspend fun flux(setting: ImageGenerationProviderSetting.Flux, prompt: String, shape: ImageShape): MediaBytes {
        val submitted = client.mediaJson(fluxRequest(setting, prompt, shape), "FLUX")
        val pollUrl = submitted.text("polling_url")
            ?: throw MediaGenerationException("FLUX", null, "no polling address in the reply")
        // The key only follows the polling address while it stays on bfl.ai.
        if (!isOnHost(pollUrl, "bfl.ai")) throw MediaGenerationException("FLUX", null, "unexpected polling host: $pollUrl")
        val urls = poll("FLUX") {
            fluxState(client.mediaJson(Request.Builder().url(pollUrl).header("x-key", setting.apiKey.trim()).get().build(), "FLUX"))
        }
        return downloadAll(urls, "FLUX").first()
    }

    private suspend fun falQueue(setting: ImageGenerationProviderSetting.Fal, submit: Request): List<MediaBytes> {
        val submitted = client.mediaJson(submit, "fal")
        val statusUrl = submitted.text("status_url")
        val responseUrl = submitted.text("response_url")
        if (statusUrl == null || responseUrl == null || !isOnHost(statusUrl, "fal.run") || !isOnHost(responseUrl, "fal.run")) {
            throw MediaGenerationException("fal", null, "the queue reply had no usable status address")
        }
        val auth = "Key ${setting.apiKey.trim()}"
        poll("fal") {
            when (val status = client.mediaJson(Request.Builder().url(statusUrl).header("Authorization", auth).get().build(), "fal").text("status")) {
                "COMPLETED" -> JobState.Done(emptyList())
                "IN_QUEUE", "IN_PROGRESS", null -> JobState.Waiting
                else -> JobState.Failed(status)
            }
        }
        val result = client.mediaJson(Request.Builder().url(responseUrl).header("Authorization", auth).get().build(), "fal")
        return downloadAll(falUrls(result), "fal")
    }

    private suspend fun replicatePredict(setting: ImageGenerationProviderSetting.Replicate, submit: Request): List<MediaBytes> {
        var prediction = client.mediaJson(submit, "Replicate")
        val urls = poll("Replicate") {
            when (val state = replicateState(prediction)) {
                JobState.Waiting -> {
                    val next = prediction["urls"].asObject()?.text("get")
                        ?.takeIf { isOnHost(it, "api.replicate.com") }
                        ?: throw MediaGenerationException("Replicate", null, "no polling address in the reply")
                    prediction = client.mediaJson(
                        Request.Builder().url(next).header("Authorization", "Bearer ${setting.apiKey.trim()}").get().build(),
                        "Replicate",
                    )
                    replicateState(prediction)
                }
                else -> state
            }
        }
        return downloadAll(urls, "Replicate")
    }

    private suspend fun poll(provider: String, step: suspend () -> JobState): List<String> {
        while (true) {
            when (val state = step()) {
                is JobState.Done -> return state.urls
                is JobState.Failed -> throw MediaGenerationException(provider, null, state.reason)
                JobState.Waiting -> delay(pollInterval)
            }
        }
    }
}

private fun https(host: String): HttpUrl.Builder = HttpUrl.Builder().scheme("https").host(host)

/** Width and height FLUX accepts (multiples of 32, about one megapixel). */
internal fun fluxSize(shape: ImageShape): Pair<Int, Int> = when (shape) {
    ImageShape.SQUARE -> 1024 to 1024
    ImageShape.LANDSCAPE -> 1344 to 768
    ImageShape.PORTRAIT -> 768 to 1344
}

internal fun ratio(shape: ImageShape, separator: Char = ':'): String = when (shape) {
    ImageShape.SQUARE -> "1${separator}1"
    ImageShape.LANDSCAPE -> "16${separator}9"
    ImageShape.PORTRAIT -> "9${separator}16"
}

internal fun fluxRequest(setting: ImageGenerationProviderSetting.Flux, prompt: String, shape: ImageShape): Request {
    val (width, height) = fluxSize(shape)
    return Request.Builder()
        .url(https("api.bfl.ai").addPathSegment("v1").addPathSegment(setting.model.trim()).build())
        .header("x-key", setting.apiKey.trim())
        .postJson(buildJsonObject {
            put("prompt", prompt)
            put("width", width)
            put("height", height)
            put("output_format", "png")
        })
        .build()
}

/** Ready carries `result.sample`; Error, Failed and the moderation states end the job. */
internal fun fluxState(body: JsonObject): JobState = when (val status = body.text("status")) {
    "Ready" -> body["result"].asObject()?.text("sample")?.let { JobState.Done(listOf(it)) }
        ?: JobState.Failed("ready without an image")
    "Error", "Failed", "Content Moderated", "Request Moderated" ->
        JobState.Failed(listOfNotNull(status, body["details"]?.toString()).joinToString(": "))
    else -> JobState.Waiting
}

internal fun ideogramRequest(setting: ImageGenerationProviderSetting.Ideogram, prompt: String, shape: ImageShape, count: Int): Request =
    Request.Builder()
        .url(https("api.ideogram.ai").addPathSegments("v2/image/generate").addPathSegment(setting.model.trim()).build())
        .header("Api-Key", setting.apiKey.trim())
        .post(
            MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("prompt", prompt)
                .addFormDataPart("aspect_ratio", ratio(shape, 'x'))
                .addFormDataPart("num_images", count.toString())
                .build()
        )
        .build()

/** Ideogram leaves `url` empty for an image its safety check removed. */
internal fun ideogramUrls(body: JsonObject): List<String> =
    (body["data"] as? JsonArray).orEmpty().mapNotNull { item ->
        val image = item as? JsonObject ?: return@mapNotNull null
        if ((image["is_image_safe"] as? JsonPrimitive)?.contentOrNull == "false") return@mapNotNull null
        image.text("url")
    }

internal fun recraftRequest(setting: ImageGenerationProviderSetting.Recraft, prompt: String, shape: ImageShape, count: Int): Request =
    Request.Builder()
        .url("https://external.api.recraft.ai/v1/images/generations")
        .header("Authorization", "Bearer ${setting.apiKey.trim()}")
        .postJson(buildJsonObject {
            put("prompt", prompt)
            put("model", setting.model.trim())
            put("size", ratio(shape))
            put("n", count)
            put("response_format", "url")
        })
        .build()

/** `data[].url`, the OpenAI-style image list Recraft answers with. */
internal fun dataUrls(body: JsonObject): List<String> =
    (body["data"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.text("url") }

internal fun stabilityRequest(setting: ImageGenerationProviderSetting.Stability, prompt: String, shape: ImageShape): Request =
    Request.Builder()
        .url(https("api.stability.ai").addPathSegments("v2beta/stable-image/generate").addPathSegment(setting.model.trim()).build())
        .header("Authorization", "Bearer ${setting.apiKey.trim()}")
        .header("Accept", "image/*")
        .post(
            MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("prompt", prompt)
                .addFormDataPart("aspect_ratio", ratio(shape))
                .addFormDataPart("output_format", "png")
                .build()
        )
        .build()

internal fun falImageSize(shape: ImageShape): String = when (shape) {
    ImageShape.SQUARE -> "square_hd"
    ImageShape.LANDSCAPE -> "landscape_16_9"
    ImageShape.PORTRAIT -> "portrait_16_9"
}

internal fun falRequest(setting: ImageGenerationProviderSetting.Fal, prompt: String, shape: ImageShape, count: Int): Request {
    val url = https("queue.fal.run").apply {
        falGenerateModel(setting.model).split('/').filter { it.isNotBlank() }.forEach { addPathSegment(it) }
    }.build()
    return Request.Builder()
        .url(url)
        .header("Authorization", "Key ${setting.apiKey.trim()}")
        .postJson(buildJsonObject {
            put("prompt", prompt)
            put("image_size", falImageSize(shape))
            put("num_images", count)
        })
        .build()
}

/** A fal edit: the prompt, the source images in the model's [field], and the count (the shape follows the sources). */
internal fun falEditRequest(
    setting: ImageGenerationProviderSetting.Fal,
    field: ImageEditField,
    prompt: String,
    count: Int,
    sources: List<MediaBytes>,
): Request {
    val model = falEditModel(setting.model)
        ?: throw MediaGenerationException("fal", null, "${setting.model} can't edit images")
    val url = https("queue.fal.run").apply {
        model.split('/').filter { it.isNotBlank() }.forEach { addPathSegment(it) }
    }.build()
    return Request.Builder()
        .url(url)
        .header("Authorization", "Key ${setting.apiKey.trim()}")
        .postJson(buildJsonObject {
            put("prompt", prompt)
            putSources(field, sources)
            put("num_images", count)
        })
        .build()
}

/** `images[].url` from a finished fal request. */
internal fun falUrls(body: JsonObject): List<String> =
    (body["images"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.text("url") }

internal fun replicateRequest(setting: ImageGenerationProviderSetting.Replicate, prompt: String, shape: ImageShape, count: Int): Request {
    val parts = setting.model.trim().split('/').filter { it.isNotBlank() }
    if (parts.size != 2) throw MediaGenerationException("Replicate", null, "model must be owner/name, got '${setting.model}'")
    return Request.Builder()
        .url(https("api.replicate.com").addPathSegments("v1/models").addPathSegment(parts[0]).addPathSegment(parts[1]).addPathSegment("predictions").build())
        .header("Authorization", "Bearer ${setting.apiKey.trim()}")
        .header("Prefer", "wait=60")
        .postJson(buildJsonObject {
            putJsonObject("input") {
                put("prompt", prompt)
                put("aspect_ratio", ratio(shape))
                put("num_outputs", count)
                put("output_format", "png")
            }
        })
        .build()
}

/** A Replicate edit: the prompt and the source images in the model's [field]; one image per prediction. */
internal fun replicateEditRequest(
    setting: ImageGenerationProviderSetting.Replicate,
    field: ImageEditField,
    prompt: String,
    shape: ImageShape,
    sources: List<MediaBytes>,
): Request {
    val parts = setting.model.trim().split('/').filter { it.isNotBlank() }
    if (parts.size != 2) throw MediaGenerationException("Replicate", null, "model must be owner/name, got '${setting.model}'")
    return Request.Builder()
        .url(https("api.replicate.com").addPathSegments("v1/models").addPathSegment(parts[0]).addPathSegment(parts[1]).addPathSegment("predictions").build())
        .header("Authorization", "Bearer ${setting.apiKey.trim()}")
        .header("Prefer", "wait=60")
        .postJson(buildJsonObject {
            putJsonObject("input") {
                put("prompt", prompt)
                putSources(field, sources)
                put("aspect_ratio", ratio(shape))
                put("output_format", "png")
            }
        })
        .build()
}

/** A prediction's state; `output` is a URL or a list of them. */
internal fun replicateState(body: JsonObject): JobState = when (val status = body.text("status")) {
    "succeeded" -> JobState.Done(
        when (val output = body["output"]) {
            is JsonArray -> output.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            is JsonPrimitive -> listOfNotNull(output.contentOrNull)
            else -> emptyList()
        }
    )
    "failed", "canceled" -> JobState.Failed(body.text("error") ?: status)
    else -> JobState.Waiting
}

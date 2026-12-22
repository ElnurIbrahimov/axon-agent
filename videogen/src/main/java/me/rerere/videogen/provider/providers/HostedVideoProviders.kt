package me.rerere.videogen.provider.providers

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.videogen.model.ImageRole
import me.rerere.videogen.model.VideoGenerationError
import me.rerere.videogen.model.VideoGenerationInput
import me.rerere.videogen.model.VideoGenerationOutput
import me.rerere.videogen.model.VideoGenerationRequest
import me.rerere.videogen.model.VideoGenerationStatus
import me.rerere.videogen.model.VideoGenerationTask
import me.rerere.videogen.provider.VideoGenerationProvider
import me.rerere.videogen.provider.VideoGenerationProviderSetting
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * The call's outcome as a Result for the caller to handle. Unlike the stdlib catch-all it
 * lets a cancellation through, so a stopped poll stops instead of reporting a failure.
 */
internal inline fun <T> videoResult(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}

private fun https(host: String): HttpUrl.Builder = HttpUrl.Builder().scheme("https").host(host)

/** The photo an image-to-video request starts from (its first frame), if it has one. */
internal fun VideoGenerationRequest.firstFrame(): String? =
    inputs.filterIsInstance<VideoGenerationInput.Image>().firstOrNull { it.role == ImageRole.FIRST_FRAME }?.url

/** Runway's limit for an image sent as a data URI, measured on the encoded URI (docs: assets/inputs). */
internal const val RUNWAY_DATA_URI_MAX_CHARS = 5 * 1024 * 1024

/**
 * Runway: `POST /v1/text_to_video` returns a task id; `GET /v1/tasks/{id}` reports it.
 * Every request carries the API version header. Docs: docs.dev.runwayml.com
 */
class RunwayVideoGenerationProvider(
    private val client: OkHttpClient,
) : VideoGenerationProvider<VideoGenerationProviderSetting.Runway> {
    override val id: String = "runway"

    override suspend fun create(setting: VideoGenerationProviderSetting.Runway, request: VideoGenerationRequest): Result<VideoGenerationTask> =
        videoResult {
            val root = client.executeJson(runwayCreateRequest(setting, request), id)
            VideoGenerationTask(
                id = root.string("id") ?: error("Runway response does not contain id"),
                provider = id,
                model = setting.model,
                status = VideoGenerationStatus.QUEUED,
                metadata = root,
            )
        }

    override suspend fun query(setting: VideoGenerationProviderSetting.Runway, taskId: String): Result<VideoGenerationTask> =
        videoResult {
            val get = runwayAuthorized(setting, https("api.dev.runwayml.com").addPathSegments("v1/tasks").addPathSegment(taskId).build()).get().build()
            parseRunwayTask(client.executeJson(get, id), setting.model)
        }
}

internal const val RUNWAY_VERSION = "2024-11-06"

private fun runwayAuthorized(setting: VideoGenerationProviderSetting.Runway, url: HttpUrl): Request.Builder =
    Request.Builder().url(url)
        .header("Authorization", "Bearer ${setting.apiKey.trim()}")
        .header("X-Runway-Version", RUNWAY_VERSION)

/**
 * Runway names ratios by pixel size; gen4.5 takes 1280:720 or 720:1280 and 2-10 seconds. A photo
 * to animate goes to `POST /v1/image_to_video` as `promptImage` (an HTTPS URL or a data URI of at
 * most 5 MB); text alone goes to `/v1/text_to_video`.
 */
internal fun runwayCreateRequest(setting: VideoGenerationProviderSetting.Runway, request: VideoGenerationRequest): Request {
    val photo = request.firstFrame()
    if (photo != null) {
        require(photo.length <= RUNWAY_DATA_URI_MAX_CHARS) {
            "Runway takes a photo of at most 5 MB as sent; this one is larger. Use a smaller photo."
        }
    }
    val path = if (photo != null) "v1/image_to_video" else "v1/text_to_video"
    return runwayAuthorized(setting, https("api.dev.runwayml.com").addPathSegments(path).build())
        .postJson(buildJsonObject {
            request.extraParameters.forEach { (key, value) -> put(key, value) }
            put("model", setting.model)
            photo?.let { put("promptImage", it) }
            put("promptText", request.prompt.orEmpty().take(1000))
            put("ratio", if (request.aspectRatio == "9:16") "720:1280" else "1280:720")
            put("duration", (request.durationSeconds?.takeIf { it > 0 } ?: 5).coerceIn(2, 10))
        })
        .build()
}

internal fun parseRunwayTask(root: JsonObject, model: String): VideoGenerationTask = VideoGenerationTask(
    id = root.string("id") ?: error("Runway task does not contain id"),
    provider = "runway",
    model = model,
    status = when (root.string("status")) {
        "PENDING", "THROTTLED" -> VideoGenerationStatus.QUEUED
        "RUNNING" -> VideoGenerationStatus.RUNNING
        "SUCCEEDED" -> VideoGenerationStatus.SUCCEEDED
        "FAILED" -> VideoGenerationStatus.FAILED
        "CANCELLED" -> VideoGenerationStatus.CANCELLED
        else -> VideoGenerationStatus.UNKNOWN
    },
    outputs = (root["output"] as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        .map { VideoGenerationOutput(url = it) },
    error = (root.string("failure") ?: root.string("failureCode"))?.let { VideoGenerationError(root.string("failureCode"), it) },
    metadata = root,
)

/**
 * Luma Dream Machine: `POST /dream-machine/v1/generations/video`, then
 * `GET /dream-machine/v1/generations/{id}` until `completed`. Docs: docs.lumalabs.ai
 */
class LumaVideoGenerationProvider(
    private val client: OkHttpClient,
) : VideoGenerationProvider<VideoGenerationProviderSetting.Luma> {
    override val id: String = "luma"

    override suspend fun create(setting: VideoGenerationProviderSetting.Luma, request: VideoGenerationRequest): Result<VideoGenerationTask> =
        videoResult { parseLumaGeneration(client.executeJson(lumaCreateRequest(setting, request), id), setting.model) }

    override suspend fun query(setting: VideoGenerationProviderSetting.Luma, taskId: String): Result<VideoGenerationTask> =
        videoResult {
            val get = Request.Builder()
                .url(https("api.lumalabs.ai").addPathSegments("dream-machine/v1/generations").addPathSegment(taskId).build())
                .header("Authorization", "Bearer ${setting.apiKey.trim()}")
                .get().build()
            parseLumaGeneration(client.executeJson(get, id), setting.model)
        }
}

private val LUMA_RATIOS = setOf("1:1", "16:9", "9:16", "4:3", "3:4", "21:9", "9:21")
private val LUMA_RESOLUTIONS = setOf("540p", "720p", "1080p", "4k")

internal fun lumaCreateRequest(setting: VideoGenerationProviderSetting.Luma, request: VideoGenerationRequest): Request {
    // Luma's docs: "You should upload and use your own cdn image urls, currently this is the only
    // way to pass an image". A photo on the phone can't be sent, so say so rather than drop it.
    require(request.inputs.isEmpty()) {
        "Luma can't take a photo from the phone (its API only takes images already hosted on the web). Pick another video service to animate a photo."
    }
    return Request.Builder()
        .url(https("api.lumalabs.ai").addPathSegments("dream-machine/v1/generations/video").build())
        .header("Authorization", "Bearer ${setting.apiKey.trim()}")
        .postJson(buildJsonObject {
            request.extraParameters.forEach { (key, value) -> put(key, value) }
            put("prompt", request.prompt.orEmpty())
            put("model", setting.model)
            put("aspect_ratio", request.aspectRatio?.takeIf { it in LUMA_RATIOS } ?: "16:9")
            request.resolution?.lowercase()?.takeIf { it in LUMA_RESOLUTIONS }?.let { put("resolution", it) }
            put("duration", if ((request.durationSeconds ?: 5) >= 7) "9s" else "5s")
        })
        .build()
}

internal fun parseLumaGeneration(root: JsonObject, model: String): VideoGenerationTask = VideoGenerationTask(
    id = root.string("id") ?: error("Luma response does not contain id"),
    provider = "luma",
    model = root.string("model") ?: model,
    status = when (root.string("state")) {
        "queued" -> VideoGenerationStatus.QUEUED
        "dreaming" -> VideoGenerationStatus.RUNNING
        "completed" -> VideoGenerationStatus.SUCCEEDED
        "failed" -> VideoGenerationStatus.FAILED
        else -> VideoGenerationStatus.UNKNOWN
    },
    outputs = root.obj("assets")?.string("video")?.let { listOf(VideoGenerationOutput(url = it)) }.orEmpty(),
    error = root.string("failure_reason")?.let { VideoGenerationError(null, it) },
    metadata = root,
)

/**
 * fal: any video model on the queue API. Submit to `https://queue.fal.run/<model>`; status and
 * result live under the model's owner/app: `/<owner>/<app>/requests/{id}[/status]`. Docs: fal.ai/docs
 */
class FalVideoGenerationProvider(
    private val client: OkHttpClient,
) : VideoGenerationProvider<VideoGenerationProviderSetting.Fal> {
    override val id: String = "fal"

    override suspend fun create(setting: VideoGenerationProviderSetting.Fal, request: VideoGenerationRequest): Result<VideoGenerationTask> =
        videoResult {
            val root = client.executeJson(falVideoCreateRequest(setting, request), id)
            VideoGenerationTask(
                id = root.string("request_id") ?: error("fal response does not contain request_id"),
                provider = id,
                model = setting.model,
                status = VideoGenerationStatus.QUEUED,
                metadata = root,
            )
        }

    override suspend fun query(setting: VideoGenerationProviderSetting.Fal, taskId: String): Result<VideoGenerationTask> =
        videoResult {
            val status = client.executeJson(falAuthorized(setting, falRequestUrl(setting.model, taskId, status = true)).get().build(), id)
            when (status.string("status")) {
                "COMPLETED" -> {
                    // A failed request also ends COMPLETED; its result call answers the error. Only a
                    // refusal of the request itself is that verdict: an outage, a rate limit or a
                    // key problem on this one call says nothing about the video, so it is asked again.
                    val result = try {
                        client.executeJson(falAuthorized(setting, falRequestUrl(setting.model, taskId, status = false)).get().build(), id)
                    } catch (e: VideoGenerationApiException) {
                        if (!isFinalFalRefusal(e.statusCode)) throw e
                        return@videoResult VideoGenerationTask(
                            id = taskId, provider = id, model = setting.model,
                            status = VideoGenerationStatus.FAILED, error = VideoGenerationError(e.code, e.message),
                        )
                    }
                    parseFalVideoResult(result, taskId, setting.model)
                }
                "IN_PROGRESS" -> VideoGenerationTask(taskId, id, setting.model, VideoGenerationStatus.RUNNING, metadata = status)
                else -> VideoGenerationTask(taskId, id, setting.model, VideoGenerationStatus.QUEUED, metadata = status)
            }
        }
}

/** Whether fal's answer to the result call is about the request (422, 400, ...), not about this moment or this key. */
internal fun isFinalFalRefusal(statusCode: Int): Boolean =
    statusCode in 400..499 && statusCode !in setOf(401, 402, 403, 408, 409, 425, 429)

private fun falAuthorized(setting: VideoGenerationProviderSetting.Fal, url: HttpUrl): Request.Builder =
    Request.Builder().url(url).header("Authorization", "Key ${setting.apiKey.trim()}")

private fun falModelSegments(model: String): List<String> = model.trim().trim('/').split('/').filter { it.isNotBlank() }

/** Status and result live under owner/app only; the full model path answers 405 there. */
internal fun falRequestUrl(model: String, requestId: String, status: Boolean): HttpUrl {
    val segments = falModelSegments(model)
    require(segments.size >= 2) { "fal model must be owner/app[/path], got '$model'" }
    return https("queue.fal.run").addPathSegment(segments[0]).addPathSegment(segments[1])
        .addPathSegment("requests").addPathSegment(requestId)
        .apply { if (status) addPathSegment("status") }
        .build()
}

private val FAL_RATIOS = setOf("16:9", "9:16", "1:1")

/**
 * The fal endpoint that animates a photo for [model]: itself when it is an image-to-video model,
 * its image-to-video sibling when it is a text-to-video one (same owner/app, so polling is the
 * same), else null.
 */
internal fun falImageToVideoModel(model: String): String? = when {
    "image-to-video" in model -> model
    "text-to-video" in model -> model.replace("text-to-video", "image-to-video")
    else -> null
}

/**
 * The input that holds the photo on a fal image-to-video model, as its API page names it: Kling
 * v3 takes `start_image_url`; the others (Hailuo, Kling 2.x, ...) take `image_url`. Both take a
 * base64 data URI ("You can pass a Base64 data URI as a file input").
 */
internal fun falImageField(model: String): String = if ("kling-video/v3/" in model) "start_image_url" else "image_url"

internal fun falVideoCreateRequest(setting: VideoGenerationProviderSetting.Fal, request: VideoGenerationRequest): Request {
    val photo = request.firstFrame()
    val model = if (photo == null) setting.model else falImageToVideoModel(setting.model)
        ?: throw IllegalArgumentException(
            "The fal model ${setting.model} can't take a photo: it has no image-to-video endpoint. Pick an image-to-video model in Settings -> Video generation.",
        )
    val url = https("queue.fal.run").apply { falModelSegments(model).forEach { addPathSegment(it) } }.build()
    return falAuthorized(setting, url)
        .postJson(buildJsonObject {
            request.extraParameters.forEach { (key, value) -> put(key, value) }
            put("prompt", request.prompt.orEmpty())
            photo?.let { put(falImageField(model), it) }
            request.aspectRatio?.takeIf { it in FAL_RATIOS }?.let { put("aspect_ratio", it) }
            request.durationSeconds?.takeIf { it > 0 }?.let { put("duration", it.coerceIn(3, 15).toString()) }
        })
        .build()
}

internal fun parseFalVideoResult(root: JsonObject, requestId: String, model: String): VideoGenerationTask {
    val url = root.obj("video")?.string("url")
    return VideoGenerationTask(
        id = requestId,
        provider = "fal",
        model = model,
        status = if (url != null) VideoGenerationStatus.SUCCEEDED else VideoGenerationStatus.FAILED,
        outputs = url?.let { listOf(VideoGenerationOutput(url = it, mimeType = root.obj("video")?.string("content_type") ?: "video/mp4")) }.orEmpty(),
        error = if (url == null) VideoGenerationError(null, "fal finished without a video") else null,
        metadata = root,
    )
}

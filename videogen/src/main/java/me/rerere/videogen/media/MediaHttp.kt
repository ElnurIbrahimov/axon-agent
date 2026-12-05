package me.rerere.videogen.media

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.common.http.await
import me.rerere.common.http.bytesWithin
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import me.rerere.videogen.provider.providers.videoGenerationJson

/** A media request the vendor refused or answered with something unusable. */
class MediaGenerationException(
    val provider: String,
    val statusCode: Int?,
    override val message: String,
) : Exception("$provider: ${statusCode?.let { "($it) " }.orEmpty()}$message")

/** The largest file a generation may hand back (a 4K image or several minutes of audio). */
internal const val MAX_MEDIA_BYTES = 40L * 1024 * 1024

/** Bytes and their type from a vendor's response or result URL. */
class MediaBytes(val bytes: ByteArray, val mimeType: String)

internal suspend fun OkHttpClient.mediaJson(request: Request, provider: String): JsonObject =
    newCall(request).await().use { response ->
        val text = response.body.string()
        val body = parseObject(text)
        if (!response.isSuccessful) {
            throw MediaGenerationException(provider, response.code, body?.let(::errorMessage) ?: text.take(300).ifBlank { response.message })
        }
        body ?: throw MediaGenerationException(provider, response.code, "reply was not JSON: ${text.take(200)}")
    }

internal suspend fun OkHttpClient.mediaBytes(request: Request, provider: String): MediaBytes =
    newCall(request).await().use { response ->
        if (!response.isSuccessful) {
            val text = response.body.string()
            val body = parseObject(text)
            throw MediaGenerationException(provider, response.code, body?.let(::errorMessage) ?: text.take(300).ifBlank { response.message })
        }
        val length = response.body.contentLength()
        if (length > MAX_MEDIA_BYTES) throw MediaGenerationException(provider, response.code, "result too large ($length bytes)")
        val bytes = response.body.bytesWithin(MAX_MEDIA_BYTES)
            ?: throw MediaGenerationException(provider, response.code, "result too large (over $MAX_MEDIA_BYTES bytes)")
        if (bytes.isEmpty()) throw MediaGenerationException(provider, response.code, "empty result")
        MediaBytes(bytes, response.header("Content-Type")?.substringBefore(';')?.trim().orEmpty())
    }

/** Downloads a finished result. No credentials go with it: result URLs are signed CDN links. */
internal suspend fun OkHttpClient.download(url: String, provider: String): MediaBytes {
    val parsed = url.toHttpUrlOrNull()
    if (parsed == null || !parsed.isHttps) throw MediaGenerationException(provider, null, "result address is not https: $url")
    return mediaBytes(Request.Builder().url(parsed).get().build(), provider)
}

/** The body as a JSON object; null when it is not one (vendors answer some errors in plain text). */
internal fun parseObject(text: String): JsonObject? = try {
    videoGenerationJson.parseToJsonElement(text) as? JsonObject
} catch (_: IllegalArgumentException) {
    null
}

/** True when [url] is on [host] or one of its subdomains, so a key may follow it there. */
internal fun isOnHost(url: String, host: String): Boolean {
    val h = url.toHttpUrlOrNull()?.takeIf { it.isHttps }?.host ?: return false
    return h == host || h.endsWith(".$host")
}

/** The usual places vendors put a readable error. */
internal fun errorMessage(body: JsonObject): String? {
    val error = body["error"]
    return when (error) {
        is JsonPrimitive -> error.contentOrNull
        is JsonObject -> error.text("message") ?: error.text("detail")
        else -> null
    } ?: body.text("message") ?: body.text("detail") ?: body.text("failure_reason")
        ?: (body["errors"] as? JsonArray)?.firstOrNull()?.let { (it as? JsonPrimitive)?.contentOrNull ?: it.toString() }
}

internal fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

internal fun JsonElement?.asObject(): JsonObject? = this as? JsonObject

/** The MIME type for a result, from the response when it said one, else from the URL. */
internal fun mimeFor(declared: String, url: String = "", fallback: String): String = when {
    declared.isNotBlank() && declared != "application/octet-stream" && declared != "binary/octet-stream" -> declared
    url.substringBefore('?').endsWith(".png", true) -> "image/png"
    url.substringBefore('?').endsWith(".jpg", true) || url.substringBefore('?').endsWith(".jpeg", true) -> "image/jpeg"
    url.substringBefore('?').endsWith(".webp", true) -> "image/webp"
    url.substringBefore('?').endsWith(".mp3", true) -> "audio/mpeg"
    url.substringBefore('?').endsWith(".wav", true) -> "audio/wav"
    url.substringBefore('?').endsWith(".mp4", true) -> "video/mp4"
    else -> fallback
}

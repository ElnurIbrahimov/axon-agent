package me.rerere.ai.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

class HttpException(
    message: String,
    val statusCode: Int? = null,
    /** How long the server asked us to wait before retrying, when it said so. */
    var retryAfterMs: Long? = null,
) : RuntimeException(message)

/**
 * A provider that runs its own retry ladder (Gemini OAuth: every endpoint, then backoff) gave up.
 * The generation loop must not run the whole ladder again; [cause] still carries the last
 * failure, so failover can read its status.
 */
class ProviderRetriesExhaustedException(message: String, cause: Throwable) : RuntimeException(message, cause)

/**
 * Records the wait the server asked for on this error: `retry-after-ms` (OpenAI),
 * `retry-after` in seconds or as an HTTP date, or Gemini's `RetryInfo.retryDelay` in the
 * body. A value already set is kept when nothing new is found.
 */
fun HttpException.withRetryAfter(headers: okhttp3.Headers?, body: String?): HttpException {
    retryAfterHintMs(headers, body)?.let { retryAfterMs = it }
    return this
}

private val GEMINI_RETRY_DELAY = Regex(""""retryDelay"\s*:\s*"(\d+(?:\.\d+)?)s"""")

internal fun retryAfterHintMs(
    headers: okhttp3.Headers?,
    body: String?,
    nowMs: Long = System.currentTimeMillis(),
): Long? {
    headers?.get("retry-after-ms")?.trim()?.toDoubleOrNull()?.takeIf { it >= 0 }?.let { return it.toLong() }
    val retryAfter = headers?.get("retry-after")?.trim()
    if (!retryAfter.isNullOrEmpty()) {
        retryAfter.toDoubleOrNull()?.takeIf { it >= 0 }?.let { return (it * 1_000).toLong() }
        headers.getDate("retry-after")?.let { return (it.time - nowMs).coerceAtLeast(0) }
    }
    if (body != null) {
        GEMINI_RETRY_DELAY.find(body)?.groupValues?.get(1)?.toDoubleOrNull()?.let { return (it * 1_000).toLong() }
    }
    return null
}

/**
 * Builds the [HttpException] for a failed HTTP response, preserving the status code so the
 * retry guards can tell a deterministic 4xx from a transient 5xx. Parses the body as JSON
 * when possible and falls back to a plain message for non-JSON bodies.
 */
fun httpErrorFromResponse(code: Int, body: String, headers: okhttp3.Headers? = null): HttpException =
    runCatching { Json.parseToJsonElement(body).parseErrorDetail(code) }
        .getOrElse { HttpException("Failed to get response: $code $body", code) }
        .withRetryAfter(headers, body)

/**
 * Parses an error body into an [HttpException]. [statusCode] is optional: pass the HTTP
 * response code when the error came from a response (stream-close paths have it, mid-stream
 * error events don't) so downstream retry classification can tell a deterministic 4xx from
 * a transient 5xx. When no code is provided, a numeric `code` / `status_code` embedded in
 * the payload itself is used when present — several providers only report their status there.
 */
fun JsonElement.parseErrorDetail(statusCode: Int? = null): HttpException {
    return when (this) {
        is JsonObject -> {
            val effectiveStatus = statusCode ?: embeddedStatusCode()
            // 尝试获取常见的错误字段
            val errorFields = listOf("error", "detail", "message", "description")

            // 查找第一个存在的错误字段
            val foundField = errorFields.firstOrNull { this[it] != null }

            if (foundField != null) {
                // 递归解析找到的字段值
                this[foundField]!!.parseErrorDetail(effectiveStatus)
            } else {
                // 如果没有找到任何错误字段，序列化整个对象
                HttpException(Json.encodeToString(JsonElement.serializer(), this), effectiveStatus)
            }
        }

        is JsonArray -> {
            if (this.isEmpty()) {
                HttpException("Unknown error: Empty JSON array", statusCode)
            } else {
                // 递归解析数组的第一个元素
                this.first().parseErrorDetail(statusCode)
            }
        }

        is JsonPrimitive -> {
            // 对于基本类型，直接使用其内容 (covers JsonNull too — it's a JsonPrimitive subclass)
            HttpException(this.jsonPrimitive.content, statusCode)
        }
    }
}

/**
 * Reads a numeric HTTP status embedded in an error payload (`code` / `status_code` keys).
 * Only plausible HTTP codes (100..599) are accepted so provider-internal codes (gRPC
 * statuses, business codes) are not mistaken for HTTP statuses.
 */
private fun JsonElement.embeddedStatusCode(): Int? {
    if (this !is JsonObject) return null
    for (key in listOf("code", "status_code")) {
        val value = (this[key] as? JsonPrimitive)?.intOrNull
        if (value != null && value in 100..599) return value
    }
    return null
}

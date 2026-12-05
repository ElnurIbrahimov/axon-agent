package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.JsonElement
import me.rerere.common.android.LogEntry
import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.ai.net.FilledSecrets
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.SecretRedaction
import okhttp3.Interceptor
import okhttp3.Response
import okio.Buffer

class RequestLoggingInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        if (!Logging.isRequestLoggingEnabled()) {
            return chain.proceed(chain.request())
        }

        val request = chain.request()
        val startTime = System.currentTimeMillis()
        // web_fetch's filled {{key:NAME}} values: masked wherever they would land in the ring.
        val filled = request.tag(FilledSecrets::class.java)
        fun String.masked(): String = filled?.mask(this) ?: this

        val requestHeaders = request.headers.toMap().mapValues { it.value.masked() }
        val requestBody = request.body?.let { body ->
            val buffer = Buffer()
            body.writeTo(buffer)
            // Cap the captured copy: image-edit multiparts / large base64
            // chats used to duplicate megabytes into the logging path.
            val take = minOf(buffer.size, REQUEST_LOG_BODY_CAPTURE_BYTES)
            val truncated = buffer.size > take
            val raw = buffer.readUtf8(take)
            if (truncated) raw + "\n… [body truncated]" else raw
        }?.let { rawBody ->
            redactRequestBodyForLog(rawBody.masked(), request.body?.contentType()?.toString())
        }
        val loggedUrl = redactUrlForLog(request.url.toString().masked())

        val response: Response
        var error: String? = null

        try {
            response = chain.proceed(request)
        } catch (e: Exception) {
            error = e.message?.masked()
            Logging.logRequest(
                LogEntry.RequestLog(
                    tag = "HTTP",
                    url = loggedUrl,
                    method = request.method,
                    requestHeaders = requestHeaders,
                    requestBody = requestBody,
                    error = error
                )
            )
            throw e
        }

        val durationMs = System.currentTimeMillis() - startTime
        val responseHeaders = response.headers.toMap().mapValues { it.value.masked() }

        Logging.logRequest(
            LogEntry.RequestLog(
                tag = "HTTP",
                url = loggedUrl,
                method = request.method,
                requestHeaders = requestHeaders,
                requestBody = requestBody,
                responseCode = response.code,
                responseHeaders = responseHeaders,
                durationMs = durationMs,
                error = error
            )
        )

        return response
    }

    private fun okhttp3.Headers.toMap(): Map<String, String> {
        return names().associateWith { name ->
            if (isSensitiveHeaderName(name)) {
                "██"
            } else {
                get(name) ?: ""
            }
        }
    }
}

/**
 * Header names whose values must never land in the request-log ring. The ring is viewable
 * and exportable from Settings, so it is treated as leaving the device.
 */
internal fun isSensitiveHeaderName(name: String): Boolean {
    val lower = name.lowercase()
    if (lower in setOf(
            "authorization", "proxy-authorization", "cookie", "set-cookie",
            "x-api-key", "x-goog-api-key", "private-token",
        )
    ) {
        return true
    }
    return lower.contains("token") || lower.contains("key") ||
        lower.contains("secret") || lower.contains("auth") ||
        // Align with SecretRedaction/McpHeaderRedactor, which both treat
        // `signature`-style names as sensitive.
        lower.contains("signature")
}

/** Cap on the request body mirrored into the (viewable) log ring. */
private const val REQUEST_LOG_BODY_CAPTURE_BYTES = 256L * 1024

/**
 * Masks values of credential-shaped query parameters before the URL
 * is recorded in the viewable/exportable request-log ring. Google's Vertex API-key mode
 * appends `?key=…`; headers/body redaction never sees that. Pure - unit-tested.
 */
internal fun redactUrlForLog(url: String): String {
    val queryStart = url.indexOf('?')
    if (queryStart < 0) return url
    val base = url.substring(0, queryStart)
    val query = url.substring(queryStart + 1)
    val masked = query.split('&').joinToString("&") { pair ->
        val eq = pair.indexOf('=')
        if (eq < 0) {
            pair
        } else {
            val name = pair.substring(0, eq).lowercase()
            if (name in SENSITIVE_QUERY_PARAMS) "${pair.substring(0, eq)}=\u2588\u2588" else pair
        }
    }
    return "$base?$masked"
}

private val SENSITIVE_QUERY_PARAMS = setOf(
    "key", "api_key", "api-key", "apikey", "access_token", "refresh_token", "token", "secret",
    "client_secret", "code", "password", "jwt", "assertion", "sig", "signature",
    "device_code", "code_verifier",
    // presigned-URL credential families (S3 / GCS / Azure);
    // these passed through verbatim while the ring is on-screen and copyable.
    "x-amz-signature", "x-amz-credential", "x-amz-security-token", "x-goog-signature",
)

/**
 * Masks credential-shaped values inside a request body before it is stored in the
 * shareable log ring. JSON bodies walk the shared [SecretRedaction]; form-urlencoded
 * bodies are masked pair-by-pair when the caller knows the content type (OAuth token
 * exchanges post client_secret / refresh_token / code that way). Anything else passes
 * through untouched.
 */
internal fun redactRequestBodyForLog(body: String?, contentType: String? = null): String? {
    if (body.isNullOrBlank()) return body
    if (contentType?.contains("x-www-form-urlencoded", ignoreCase = true) == true) {
        return redactFormBodyForLog(body)
    }
    val trimmed = body.trimStart()
    if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return body
    val element: JsonElement = runCatching { JsonInstant.parseToJsonElement(body) }.getOrNull() ?: return body
    return runCatching {
        JsonInstant.encodeToString(JsonElement.serializer(), SecretRedaction.redact(element))
    }.getOrElse { body }
}

/**
 * Masks credential-shaped values in a form-urlencoded body. Names go through the shared
 * [SecretRedaction] matcher plus the OAuth authorisation `code`, which is bearer-shaped
 * even though its name does not read as sensitive.
 */
internal fun redactFormBodyForLog(body: String): String =
    body.split('&').joinToString("&") { pair ->
        val name = pair.substringBefore('=')
        if (SecretRedaction.isSensitiveKey(name) || name.equals("code", ignoreCase = true)) {
            val separator = if (pair.contains('=')) "=" else ""
            "$name$separator${SecretRedaction.MASK}"
        } else {
            pair
        }
    }

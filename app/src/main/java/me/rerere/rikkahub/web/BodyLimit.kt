package me.rerere.rikkahub.web

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.utils.JsonInstant
import java.io.ByteArrayOutputStream

/** The body was larger than its route allows: answered 413 without reading the rest. */
class PayloadTooLargeException(message: String) : ApiException(message, HttpStatusCode.PayloadTooLarge)

/** The unauthenticated login and pairing bodies are a password or a code: a few KB at most. */
internal const val AUTH_BODY_LIMIT_BYTES = 8 * 1024

/**
 * Reads at most [maxBytes] of the request body. Ktor's JSON converter reads a whole body into
 * memory first and no limit was installed, so one multi-gigabyte POST to the login route (which
 * needs no token) ran the whole app out of memory: the bot, running replies and all.
 */
internal suspend fun ApplicationCall.receiveBoundedText(maxBytes: Int): String {
    request.headers[HttpHeaders.ContentLength]?.toLongOrNull()?.let { declared ->
        if (declared > maxBytes) throw PayloadTooLargeException("Request body too large")
    }
    val bytes = withContext(Dispatchers.IO) {
        receiveStream().use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) throw PayloadTooLargeException("Request body too large")
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        }
    }
    return bytes.decodeToString()
}

/** [receiveBoundedText] decoded as JSON with the server's own settings. */
internal suspend inline fun <reified T> ApplicationCall.receiveBoundedJson(
    maxBytes: Int,
    json: Json = JsonInstant,
): T {
    val text = receiveBoundedText(maxBytes)
    return try {
        json.decodeFromString<T>(text)
    } catch (_: IllegalArgumentException) {
        // SerializationException is an IllegalArgumentException.
        throw BadRequestException("Malformed request body")
    }
}

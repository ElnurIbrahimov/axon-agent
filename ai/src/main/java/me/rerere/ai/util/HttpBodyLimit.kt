package me.rerere.ai.util

import okhttp3.Response

/**
 * Bounded HTTP body reads for the provider layer. Provider base URLs are
 * user-configurable (often third-party proxies): a broken or hostile endpoint could push a
 * multi-MB/GB body straight into the app heap or into user-visible error text. :search
 * already bounds every read; this is the :ai twin.
 */
object HttpBodyLimit {
    /** Error bodies embedded into user-visible error cards / exceptions. */
    const val ERROR_BYTES = 4L * 1024

    /** Model lists, balances, token endpoints, plan metadata. */
    const val LIST_BYTES = 2L * 1024 * 1024

    /** Chat/completions and other chat-sized payloads. */
    const val CHAT_BYTES = 8L * 1024 * 1024

    /**
     * One generated image, as base64 inside JSON. A result of several large images ran past
     * [CHAT_BYTES], was cut, and failed to parse after the images had been paid for.
     */
    const val IMAGE_BYTES_PER_IMAGE = 24L * 1024 * 1024

    /** The read limit for a response holding [count] generated images (1 to 4). */
    fun imageBytes(count: Int): Long = IMAGE_BYTES_PER_IMAGE * count.coerceIn(1, 4)

    private const val TRUNCATION_SUFFIX = "\n… [response truncated]"

    /**
     * Reads the body as UTF-8, buffering at most [maxBytes] + 1 bytes. Returns the full
     * text when the body fits; otherwise the capped prefix plus a marker. Closes the
     * response (a drop-in for `response.body.string()`).
     */
    /**
     * Best-effort read for SSE onFailure handlers. The response passed
     * to an EventSourceListener failure is "stripped" by okhttp (its body belongs to the
     * stream); reading it throws IllegalStateException("Unreadable ResponseBody!"), which
     * crashed the process on the OkHttp dispatcher thread (device crash 2026-10-14, v270;
     * the same unguarded shape sat in four providers and shipped in 274). Error-body
     * extraction only DECORATES an error that already exists - never let it become the
     * error. Returns "" when the body cannot be read; callers' status-only fallbacks then
     * apply. The strict [readCappedString] keeps its loud-failure contract for the
     * double-read pin.
     */
    fun readCappedStringOrEmpty(response: Response?, maxBytes: Long = ERROR_BYTES): String =
        runCatching { response?.let { readCappedString(it, maxBytes) } }.getOrNull().orEmpty()

    /** The whole body as UTF-8, or null when it is longer than [maxBytes] (never a cut-off text). */
    fun readWithinOrNull(response: Response, maxBytes: Long): String? {
        val text = readCappedString(response, maxBytes)
        return text.takeUnless { it.endsWith(TRUNCATION_SUFFIX) }
    }

    fun readCappedString(response: Response, maxBytes: Long = CHAT_BYTES): String {
        val body = response.body ?: return ""
        val source = body.source()
        val complete = source.request(maxBytes + 1)
        val buffer = source.buffer
        val bytes = buffer.readByteArray(minOf(buffer.size, maxBytes))
        runCatching { response.close() }
        val text = bytes.toString(Charsets.UTF_8)
        return if (complete) text + TRUNCATION_SUFFIX else text
    }
}

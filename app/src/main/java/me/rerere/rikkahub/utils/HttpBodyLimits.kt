package me.rerere.rikkahub.utils

import okhttp3.ResponseBody
import okio.Buffer
import java.io.IOException

/**
 * Bounded UTF-8 read for plain HTTP responses, shared by call sites that
 * need to refuse oversized bodies (MCP OAuth discovery). The skill fetchers keep their
 * own fetcher-specific caps and error messages; new plain-response readers should use
 * this one.
 *
 * Reads at most [maxBytes]; beyond it throws a `body_too_large` IOException so a hostile
 * or buggy server cannot OOM the app. The caller owns the response and closes it.
 */
internal fun ResponseBody.readCappedUtf8(maxBytes: Long): String {
    require(maxBytes > 0) { "maxBytes must be positive" }
    val source = source()
    val buffer = Buffer()
    var total = 0L
    while (true) {
        val read = source.read(buffer, 64L * 1024)
        if (read == -1L) break
        total += read
        if (total > maxBytes) {
            throw IOException("body_too_large: response exceeds ${maxBytes / 1024}KB cap")
        }
    }
    return buffer.readUtf8()
}

package me.rerere.search.net

import java.nio.charset.Charset

private val CHARSET_RE = Regex("""charset\s*=\s*["']?([^"';\s]+)""", RegexOption.IGNORE_CASE)

/**
 * Decode the first [len] bytes of [raw] using the charset declared in [contentType],
 * falling back to UTF-8 when it is absent, malformed, or unsupported on this device.
 * Decoding everything as UTF-8 mangles every non-UTF-8 page.
 */
fun decodeBody(raw: ByteArray, len: Int, contentType: String?): String {
    val size = minOf(len, raw.size)
    val charset = charsetIn(contentType)
        // No charset in the header: the page's own <meta charset> or http-equiv line, in its
        // first 4 KB. GBK and windows-1251 pages used to come out as replacement characters.
        ?: charsetIn(META_CHARSET_RE.find(String(raw, 0, minOf(size, 4096), Charsets.ISO_8859_1))?.value)
        ?: Charsets.UTF_8
    return String(raw, 0, size, charset)
}

private fun charsetIn(text: String?): Charset? =
    text?.let { CHARSET_RE.find(it)?.groupValues?.getOrNull(1) }
        ?.let { name -> runCatching { Charset.forName(name.trim()) }.getOrNull() }

private val META_CHARSET_RE = Regex("""<meta[^>]+charset\s*=\s*["']?[^"';\s>]+""", RegexOption.IGNORE_CASE)

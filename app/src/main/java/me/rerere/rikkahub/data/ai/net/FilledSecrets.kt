package me.rerere.rikkahub.data.ai.net

import java.net.URLEncoder
import java.util.Base64
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.secure.HttpKeyStore
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The secret values one request had filled in (web_fetch's `{{key:NAME}}` from Settings › Keys),
 * with every form they can come back in: raw, URL-encoded (strict and form style), Base64
 * (padded, unpadded, URL-safe; so a Basic `user:pass` header echoed back is caught too) and
 * JSON-escaped. [mask] turns each form back into its `{{key:NAME}}` placeholder.
 *
 * The tool masks its own result with it, and it rides on the request as a tag so
 * [me.rerere.rikkahub.data.ai.RequestLoggingInterceptor] masks the same values in the log ring.
 */
class FilledSecrets(
    valuesByName: Map<String, String>,
    /**
     * Keys sent as Basic `user:pass`: a server may echo the password half on its own. A half
     * shorter than a key may be ([HttpKeyStore.MIN_VALUE_CHARS]) is not masked on its own, or
     * every page with those letters would be.
     */
    basicNames: Set<String> = emptySet(),
) {

    /** form -> placeholder, longest form first so a longer encoding is never cut by a shorter one. */
    private val forms: List<Pair<String, String>> = valuesByName
        .flatMap { (name, value) ->
            val half = value.substringAfter(':').trim()
            val password = if (name in basicNames && ':' in value && half.length >= HttpKeyStore.MIN_VALUE_CHARS) {
                formsOf(value.substringAfter(':'))
            } else {
                emptySet()
            }
            (formsOf(value) + password).map { it to placeholder(name) }
        }
        .distinctBy { it.first }
        .sortedByDescending { it.first.length }

    val isEmpty: Boolean get() = forms.isEmpty()

    /** The longest form: a value cut by a read cap leaves at most this many characters, less one. */
    val longestForm: Int = forms.maxOfOrNull { it.first.length } ?: 0

    fun mask(text: String): String {
        var out = text
        for ((form, replacement) in forms) {
            if (out.contains(form)) out = out.replace(form, replacement)
        }
        return out
    }

    // Never print a value, even through a debugger or a log of the request's tags.
    override fun toString(): String = "FilledSecrets(${forms.size} forms)"

    companion object {
        fun placeholder(name: String): String = "{{key:$name}}"

        /** [value] percent-encoded byte by byte, keeping only RFC 3986 unreserved characters. */
        fun percentEncode(value: String): String = buildString {
            for (b in value.toByteArray(Charsets.UTF_8)) {
                val c = b.toInt() and 0xff
                val ch = c.toChar()
                if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '.' || ch == '_' || ch == '~') {
                    append(ch)
                } else {
                    append('%').append(HEX[c shr 4]).append(HEX[c and 0x0f])
                }
            }
        }

        /**
         * Every form of [value], and of its trimmed self: a key saved with a stray space (before
         * the store trimmed values) is sent trimmed, since OkHttp trims header values.
         */
        internal fun formsOf(value: String): Set<String> {
            val trimmed = value.trim()
            return if (trimmed == value) encodedForms(value) else encodedForms(value) + encodedForms(trimmed)
        }

        private fun encodedForms(value: String): Set<String> {
            if (value.isEmpty()) return emptySet()
            val bytes = value.toByteArray(Charsets.UTF_8)
            val jsonEscaped = Json.encodeToString(String.serializer(), value).removeSurrounding("\"")
            return linkedSetOf(
                value,
                percentEncode(value),
                percentEncode(value).lowercaseHex(),
                URLEncoder.encode(value, "UTF-8"),
                Base64.getEncoder().encodeToString(bytes),
                Base64.getEncoder().withoutPadding().encodeToString(bytes),
                Base64.getUrlEncoder().withoutPadding().encodeToString(bytes),
                jsonEscaped,
                // PHP's json_encode writes "/" as "\/".
                jsonEscaped.replace("/", "\\/"),
                // What HttpUrl makes of the value typed into a query or a path: it encodes only a
                // few characters (a space, quotes), leaving "+ / =" as they are.
                canonicalQueryForm(value),
                canonicalPathForm(value),
                HttpUrl.Builder().scheme("https").host("h").addQueryParameter("q", value).build()
                    .encodedQuery?.removePrefix("q="),
                HttpUrl.Builder().scheme("https").host("h").addPathSegment(value).build()
                    .encodedPath.removePrefix("/"),
            ).filterNotNull().filterTo(linkedSetOf()) { it.isNotEmpty() }
        }

        private fun canonicalQueryForm(value: String): String? =
            if ('#' in value) null else "https://h/?q=$value".toHttpUrlOrNull()?.encodedQuery?.removePrefix("q=")

        private fun canonicalPathForm(value: String): String? =
            if (value.any { it == '?' || it == '#' || it == '\\' }) null
            else "https://h/$value".toHttpUrlOrNull()?.encodedPath?.removePrefix("/")

        /** The same percent-encoding with lower-case hex digits, as some servers echo it. */
        private fun String.lowercaseHex(): String = PERCENT_HEX.replace(this) { it.value.lowercase() }

        private val PERCENT_HEX = Regex("%[0-9A-F]{2}")
        private const val HEX = "0123456789ABCDEF"
    }
}

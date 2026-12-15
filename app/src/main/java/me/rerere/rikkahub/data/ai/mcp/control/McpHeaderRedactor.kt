package me.rerere.rikkahub.data.ai.mcp.control

import me.rerere.rikkahub.utils.SecretRedaction
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Display-layer redactor for sensitive MCP header values.
 *
 * The header values themselves are persisted verbatim via PreferencesStore — we need the
 * real bytes to actually authenticate against the MCP server. This object is consulted only
 * by surfaces that render headers to the user / LLM / logcat: the approval prompt, the
 * `mcp_get` and `mcp_list` tool results, the Telegram inline-keyboard prompt, and any
 * future debug log of the active MCP config.
 *
 * Matching is case-insensitive on the header name (HTTP header names are case-insensitive
 * per RFC 7230 §3.2). Values shorter than 4 chars are redacted to "…" (no last-4 dance —
 * showing the entire value would defeat the redaction).
 *
 * If a sensitive header you care about isn't matched here, ADD IT — the cost of one extra
 * entry is zero, the cost of leaking a token in a Telegram approval prompt is a refund
 * event.
 */
object McpHeaderRedactor {

    /**
     * Auth-scheme segment names (Phase 6.6). HTTP auth headers have outgrown a fixed
     * nine-name enumeration - X-Goog-Api-Key, PRIVATE-TOKEN, X-Auth, X-Hub-Signature and
     * per-vendor variants all leaked past the old list - so matching is pattern-based:
     * any hyphen-separated segment that reads as a credential marks the header sensitive.
     * Segment matching (not substring) keeps benign headers like
     * `access-control-request-headers` visible while catching every scheme seen in the wild.
     */
    private val SENSITIVE_SEGMENTS: Set<String> =
        setOf("auth", "authorization", "key", "token", "secret", "password", "passphrase", "signature", "cookie")

    fun isSensitive(headerName: String): Boolean {
        val name = headerName.trim().lowercase()
        if (name.isEmpty()) return false
        if (name.split('-').any { it in SENSITIVE_SEGMENTS }) return true
        // Shared credential-key matcher - same list as the request-log ring and the
        // /api/events redaction (Phase 3.2) so all three surfaces agree.
        return SecretRedaction.isSensitiveKey(name)
    }

    /**
     * Redact the value of one header. For sensitive names, returns `…<last4>` if the value
     * is long enough; otherwise just `…`. Pure function, no logging side effects. Plain
     * (non-sensitive) headers pass through unchanged so the LLM can see e.g. `Content-Type:
     * application/json` plainly.
     */
    fun redactHeaderValue(name: String, value: String): String {
        if (!isSensitive(name)) return value
        return if (value.length >= 4) "…${value.takeLast(4)}" else "…"
    }

    /** Bulk-redact a list of (name, value) pairs preserving order and duplicates. */
    fun redactHeaders(headers: List<Pair<String, String>>): List<Pair<String, String>> =
        headers.map { (name, value) -> name to redactHeaderValue(name, value) }

    /**
     * Counts of (sensitive, plain) headers in the input list — used by the approval prompt
     * to render the trailing "(2 secret headers, 1 plain)" summary.
     */
    fun classify(headers: List<Pair<String, String>>): Pair<Int, Int> {
        var sensitive = 0
        var plain = 0
        for ((name, _) in headers) {
            if (isSensitive(name)) sensitive++ else plain++
        }
        return sensitive to plain
    }

    /** What a masked part of a URL reads as. */
    const val URL_MASK = "REDACTED"

    /**
     * T4: a server URL as the model sees it (mcp_list, mcp_get and the other control results).
     * Hosted MCP servers often carry the credential in the URL itself: a query value
     * (`?api_key=`), the user info, or a secret path segment. Every query value, the user info, the
     * fragment and every long opaque path segment ([opaque]) are masked; the scheme, host, port and
     * readable path stay. A URL that does not parse is masked whole. The settings page shows the
     * real URL. (redactUrlForLog masks only known query names, too few for a model-facing listing.)
     */
    fun redactUrl(url: String): String {
        val parsed = url.trim().toHttpUrlOrNull() ?: return URL_MASK
        val builder = parsed.newBuilder()
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) builder.username(URL_MASK).password("")
        parsed.pathSegments.forEachIndexed { i, segment -> if (opaque(segment)) builder.setPathSegment(i, URL_MASK) }
        parsed.queryParameterNames.forEach { name -> builder.setQueryParameter(name, URL_MASK) }
        if (parsed.fragment != null) builder.fragment(URL_MASK)
        return builder.build().toString()
    }

    /** A path segment that reads like a token: 20 or more characters with both letters and digits. */
    private fun opaque(segment: String): Boolean =
        segment.length >= 20 && segment.any { it.isDigit() } && segment.any { it.isLetter() }
}

package me.rerere.rikkahub.utils

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Shared credential-shaped key matching plus JSON redaction, used by both the /api/events
 * settings stream and the (exportable) request-log ring. Kept in ONE place on purpose: a
 * leak patched in one copy but not the other is how privateKey and MCP header values
 * previously escaped.
 */
object SecretRedaction {
    const val MASK = "***"

    /**
     * Key names whose values must never leave the device. Substring matches
     * (case-insensitive) for the unambiguous cases, plus a word-boundary match for `token`
     * so legitimate fields like `maxTokens` survive.
     */
    private val SENSITIVE_KEY_SUBSTRINGS = listOf(
        "apikey", "api_key", "api-key",
        // S3-style access key IDs: an identifier, but half of a credential pair - the
        // credential-less settings.json backup must not carry it either.
        "accesskey", "access_key", "access-key",
        "password", "passwd", "passphrase", "secret",
        "credential", "authorization", "cookie",
        // Vertex service-account PEM (ProviderSetting.Google.privateKey).
        "privatekey", "private_key",
        // OAuth device and PKCE flows (Codex, Grok, Gemini sign-in) post these in the clear.
        "device_code", "code_verifier",
    )

    /**
     * Hyphen-separated segments that read as credentials in header-style names
     * (X-Auth, X-Key, X-Hub-Signature, PRIVATE-TOKEN, x-goog-api-key...). Mirrors
     * McpHeaderRedactor's matcher so the backup walker, the event stream and the header
     * redactor can never disagree about which MCP/vendor headers are sensitive - the
     * previous divergence leaked vendor-named auth headers into the default backup
     * payload and the /api/events stream.
     *
     * The match is deliberately gated on a hyphen: single-word keys like `auth` or `key`
     * are common STRUCTURAL JSON members ({"auth": {...}}, {"key": "..."}) and masking
     * their whole subtree would rewrite documents instead of redacting a credential.
     * Header-style names are the hyphenated forms.
     */
    private val SENSITIVE_SEGMENTS = setOf(
        "auth", "authorization", "key", "token", "secret", "password", "passphrase",
        "signature", "cookie",
    )

    fun isSensitiveKey(key: String): Boolean {
        val lower = key.lowercase()
        if (SENSITIVE_KEY_SUBSTRINGS.any { it in lower }) return true
        if ('-' in lower && lower.split('-').any { it.isNotEmpty() && it in SENSITIVE_SEGMENTS }) return true
        // Bare `signature`/`auth`/`key` stay
        // structural here BY DESIGN - SecretRedactionSegmentTest pins the exclusion because
        // {"signature": ...}-style JSON members are structure, not credentials; actual
        // header names are covered by the hyphen-segment rule above and by McpHeaderRedactor.
        // The pricing fields end in "PerToken"
        // (pricePromptPerToken / priceCompletionPerToken / priceCachedPromptPerToken):
        // "per" is a preposition, so these are rates, not credentials. The bare
        // endsWith("token") rule masked them; restore then merged the mask to "" and
        // Settings decoding died on the empty string for every model price.
        if (lower.endsWith("pertoken")) return false
        // Counts and limits, not credentials: max_tokens, thinking_token_budget, token_limit.
        // A custom body {"key":"max_tokens"} was masked, restored as "***", and every request to
        // that provider failed on a string where a number belongs.
        if (TOKEN_COUNT.containsMatchIn(lower) && CREDENTIAL_TOKEN_WORDS.none { it in lower }) return false
        return lower == "token" ||
            lower.endsWith("token") ||
            lower.startsWith("token_") ||
            "_token" in lower ||
            "token_" in lower
    }

    /**
     * Object-shaped name/value pairs.
     *
     * `Assistant.customHeaders` is `List<CustomHeader(name, value)>` and `customBodies` is
     * `List<CustomBody(key, value)`, so the credential-free backup and the /api/events stream carry
     * `{"name":"X-Api-Key","value":"..."}`. The per-key walk below cannot see that pairing - the
     * key is literally `value` - and the old code only handled the LIST-of-pairs shape
     * (`[["X-Api-Key","..."]]`), which is what a `List<Pair<String,String>>` serializes to. A real
     * API key therefore sat in cleartext in a document whose whole purpose is to contain none.
     *
     * The partner field names are the ones these data classes use, plus the spellings other
     * header-ish models in the tree use. Over-masking is the safe direction here: a statistics
     * object that happens to be named `token` loses a number, a credential never leaks.
     */
    private val NAME_FIELDS = listOf("name", "key", "header", "headerName", "field")

    private val VALUE_FIELDS = listOf("value", "values", "content", "secret")

    private val TOKEN_COUNT = Regex("tokens(_|$)|token_(count|limit|budget|usage)")

    private val CREDENTIAL_TOKEN_WORDS = listOf("access", "refresh", "auth", "bearer", "session", "bot", "id_token")

    /**
     * Header and body-field names are single tokens. A name with spaces ("Secret persona" on a
     * prompt injection) is a title, and masking its content destroyed prose, not a credential.
     */
    private val HEADER_SHAPED_NAME = Regex("[A-Za-z0-9_.-]+")

    /**
     * The name of a name/value credential pair ("X-Api-Key"), or null when [element] is not one.
     * Restore uses it to find the live counterpart of a masked pair.
     */
    internal fun credentialPairName(element: JsonObject): String? {
        val name = NAME_FIELDS.firstNotNullOfOrNull { field ->
            (element[field] as? JsonPrimitive)
                ?.takeIf { primitive -> primitive.isString }
                ?.content
        } ?: return null
        if (!HEADER_SHAPED_NAME.matches(name) || !isSensitiveKey(name)) return null
        return name
    }

    /** The sibling field that holds the credential for a name/value object, if this is one. */
    internal fun credentialPartner(element: JsonObject): String? {
        credentialPairName(element) ?: return null
        return VALUE_FIELDS.firstOrNull { it in element.keys }
    }

    /** Query parameter names that carry a credential in a URL. */
    private val CREDENTIAL_QUERY_NAMES = setOf(
        "key", "apikey", "api_key", "api-key", "token", "access_token", "auth", "secret",
        "password", "sig", "signature", "code",
    )

    /** A path segment that reads as a token: long, and mixing letters with digits. */
    private val TOKEN_SEGMENT = Regex("^[A-Za-z0-9_\\-]{20,}$")

    /**
     * Does [url] carry a credential? Hosted MCP servers embed theirs as a long random path segment
     * (`/api/mcp/s/<token>/mcp`) or a query key; a plain server address (`http://192.168.1.5/mcp`)
     * carries none and survives a credential-free backup intact.
     */
    internal fun urlCarriesCredential(url: String): Boolean {
        val withoutFragment = url.substringBefore('#')
        val query = withoutFragment.substringAfter('?', missingDelimiterValue = "")
        if (query.split('&').any { pair ->
                val name = pair.substringBefore('=').lowercase()
                name in CREDENTIAL_QUERY_NAMES || (name.isNotEmpty() && isSensitiveKey(name))
            }
        ) {
            return true
        }
        val path = withoutFragment.substringBefore('?').substringAfter("://", withoutFragment).substringAfter('/', "")
        return path.split('/').any { segment ->
            TOKEN_SEGMENT.matches(segment) && segment.any(Char::isDigit) && segment.any(Char::isLetter)
        }
    }

    /**
     * [redact] for a whole Settings document: also masks an MCP server URL that carries a
     * credential, which no key name reveals. Used by the web settings stream and the
     * credential-free backup; restore puts the live URL back by server id.
     */
    fun redactSettings(element: JsonElement): JsonElement {
        val redacted = redact(element)
        val root = redacted as? JsonObject ?: return redacted
        val servers = root["mcpServers"] as? JsonArray ?: return redacted
        val masked = JsonArray(servers.map { server ->
            val obj = server as? JsonObject ?: return@map server
            val url = (obj["url"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (url != null && urlCarriesCredential(url)) {
                JsonObject(obj + ("url" to JsonPrimitive(MASK)))
            } else {
                obj
            }
        })
        return JsonObject(root + ("mcpServers" to masked))
    }

    /** Deep-copies [element] with every credential-shaped value replaced by [MASK]. */
    fun redact(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> {
            val partner = credentialPartner(element)
            JsonObject(
                element.mapValues { (key, value) ->
                    if (key == partner || isSensitiveKey(key)) {
                        JsonPrimitive(MASK)
                    } else {
                        redact(value)
                    }
                }
            )
        }
        // List<Pair<String, String>> serializes as an array of [name, value] arrays (MCP
        // server headers). The value must be redacted when its partner name is sensitive -
        // a bare leaf walk cannot see the pairing.
        is JsonArray -> JsonArray(element.map { item ->
            val pair = item as? JsonArray
            val pairName = pair?.getOrNull(0)
                ?.let { (it as? JsonPrimitive)?.takeIf { primitive -> primitive.isString }?.content }
            if (pair != null && pair.size == 2 && pairName != null && isSensitiveKey(pairName)) {
                JsonArray(listOf(pair[0], JsonPrimitive(MASK)))
            } else {
                redact(item)
            }
        })
        else -> element
    }

    /**
     * Textual scrub for free-form logs (crash traces, diagnostics): a
     * credential-shaped key=value / key: "value" pair is masked. JSON goes through
     * [redact] instead; this covers text a stack trace can carry.
     */
    private val SENSITIVE_PAIR = Regex(
        "(?i)(api[_-]?key|secret|password|passwd|token|authorization|bearer|refresh[_-]?token)" +
            "(['\"]?\\s*[:=]\\s*['\"]?)([^\\s,'\")]{6,})",
    )

    /**
     * Scheme-prefixed credentials in free-form text. The SENSITIVE_PAIR
     * value group stops at the first space, so `Authorization: Bearer <token>` had only
     * the word "Bearer" masked (and "Basic", five chars, did not even reach the six-char
     * value floor); a bare `bearer|basic|token <value>` run was untouched entirely. This
     * pass masks the scheme + value as a unit and runs FIRST so the pair pass only ever
     * sees the masked remainder.
     */
    private val AUTH_SCHEME = Regex(
        "(?i)(bearer|basic|token)(\\s+)([A-Za-z0-9\\-._~+/=]{6,})",
    )

    fun redactText(text: String): String =
        SENSITIVE_PAIR.replace(AUTH_SCHEME.replace(text) { match ->
            match.groupValues[1] + match.groupValues[2] + MASK
        }) { match ->
            match.groupValues[1] + match.groupValues[2] + MASK
        }
}

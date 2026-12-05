package me.rerere.rikkahub.data.datastore.secure

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val TAG = "HttpKeyStore"

/** A key's public face: its name and the hosts it may be sent to. Never its value. */
data class HttpKeyInfo(val name: String, val hosts: List<String>)

/** A key opened for one request. Its value is never printed. */
class HttpKey(val name: String, val value: String, val hosts: List<String>) {
    override fun toString(): String = "HttpKey(name=$name, hosts=$hosts)"
}

/** [BROAD_WILDCARD]: a `*.x` anyone can make a site under ([HttpKeyStore.broadWildcard] names it). */
enum class HttpKeySaveResult { SAVED, BAD_NAME, NAME_TAKEN, BAD_HOSTS, BROAD_WILDCARD, BAD_VALUE, STORE_UNAVAILABLE }

/** What web_fetch reads from Settings › Keys: names and hosts for its description, a key opened at run time. */
interface HttpKeyLookup {
    fun list(): List<HttpKeyInfo>
    fun get(name: String): HttpKey?
}

/**
 * Settings › Keys: API keys the web tool fills in at run time as `{{key:NAME}}`, so the value
 * never enters the chat. Each value is sealed with [KeystoreAesGcm] under [KEY_ALIAS]; with no
 * Keystore nothing is saved. Each key is bound to the hosts it may be sent to: exact names, or
 * `*.suffix` for that suffix's subdomains. The [PREFS_NAME] file is excluded from Android backup
 * (data_extraction_rules.xml excludes every shared pref); a credentials backup carries the keys
 * opened, and the next launch re-seals them (PortableCredentials).
 */
class HttpKeyStore internal constructor(
    private val prefs: SharedPreferences,
    private val crypto: KeystoreAesGcm,
) : HttpKeyLookup {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        KeystoreAesGcm(KEY_ALIAS),
    )

    @Serializable
    private data class Stored(val ct: String, val iv: String, val hosts: List<String>)

    /**
     * Saves [name] for [hosts]. A null [value] keeps the sealed value already saved under
     * [name] (an edit of its hosts); a new key needs one. [isNew] (adding from the Keys page)
     * refuses a name already saved instead of silently replacing that key.
     */
    fun save(name: String, value: String?, hosts: List<String>, isNew: Boolean = false): HttpKeySaveResult {
        if (!NAME_PATTERN.matches(name)) return HttpKeySaveResult.BAD_NAME
        if (isNew && prefs.contains(PREFIX + name)) return HttpKeySaveResult.NAME_TAKEN
        if (hosts.any { broadWildcard(it) != null }) return HttpKeySaveResult.BROAD_WILDCARD
        val normalized = hosts.map { normalizeHost(it) ?: return HttpKeySaveResult.BAD_HOSTS }.distinct()
        if (normalized.isEmpty()) return HttpKeySaveResult.BAD_HOSTS
        val plain = if (value == null) {
            // An edit of the hosts: the value is re-sealed under the new binding.
            val old = read(name) ?: return HttpKeySaveResult.BAD_VALUE
            crypto.decrypt(old.ct, old.iv, aad(name, old.hosts)) ?: return HttpKeySaveResult.STORE_UNAVAILABLE
        } else {
            // Trimmed: the server gets it trimmed (OkHttp trims header values), and so does
            // every masked form; a stray pasted space would otherwise let an echo through.
            value.trim().takeIf { valueIsUsable(it) } ?: return HttpKeySaveResult.BAD_VALUE
        }
        val sealed = crypto.encrypt(plain, aad(name, normalized)) ?: return HttpKeySaveResult.STORE_UNAVAILABLE
        prefs.edit { putString(PREFIX + name, json.encodeToString(Stored.serializer(), Stored(sealed.ciphertext, sealed.iv, normalized))) }
        return HttpKeySaveResult.SAVED
    }

    override fun list(): List<HttpKeyInfo> = prefs.all.keys
        .filter { it.startsWith(PREFIX) }
        .map { it.removePrefix(PREFIX) }
        .sorted()
        .mapNotNull { name -> read(name)?.let { HttpKeyInfo(name, it.hosts) } }

    /**
     * The opened key, or null when there is none or it can't be opened: the phone's key is gone,
     * or its name or hosts were changed outside this store (they are sealed with the value).
     */
    override fun get(name: String): HttpKey? {
        val stored = read(name) ?: return null
        val value = crypto.decrypt(stored.ct, stored.iv, aad(name, stored.hosts)) ?: return null
        return HttpKey(name, value, stored.hosts)
    }

    /** The binding sealed with each value (GCM associated data): its name and its hosts. */
    private fun aad(name: String, hosts: List<String>): String = "$name|${hosts.joinToString(",")}"

    fun delete(name: String) {
        prefs.edit { remove(PREFIX + name) }
    }

    private fun read(name: String): Stored? {
        val raw = prefs.getString(PREFIX + name, null) ?: return null
        return try {
            json.decodeFromString(Stored.serializer(), raw)
        } catch (e: SerializationException) {
            Log.w(TAG, "Unreadable key entry '$name'", e)
            null
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Unreadable key entry '$name'", e)
            null
        }
    }

    companion object {
        const val KEY_ALIAS = "axon_http_keys_v1"
        const val PREFS_NAME = "http_keys"
        private const val PREFIX = "key_"
        private const val MAX_VALUE_CHARS = 8 * 1024
        const val MIN_VALUE_CHARS = 8
        val NAME_PATTERN = Regex("[a-z0-9_]{1,32}")
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * At least [MIN_VALUE_CHARS] (a shorter value would be masked wherever those letters
         * appear in a page), and no line breaks or control characters (a header value can't
         * hold them).
         */
        fun valueIsUsable(value: String): Boolean =
            value.length in MIN_VALUE_CHARS..MAX_VALUE_CHARS && value.isNotBlank() &&
                value.none { it < ' ' || it == '\u007f' }

        /**
         * [raw] as a stored host: lower case, no trailing dot, a pasted URL cut to its host.
         * `*.suffix` is kept only when the suffix is a registrable name or below one: a public
         * suffix (`*.com`, `*.co.uk`, `*.github.io`, `*.vercel.app`) is refused, since anyone can
         * register a name under it and receive the key. So is a suffix in [MULTI_TENANT]: it has
         * public suffixes below it (`*.amazonaws.com` covers `s3.amazonaws.com`). Null when it is
         * not a host.
         */
        fun normalizeHost(raw: String): String? {
            var text = raw.trim()
            if ("://" in text) text = text.toHttpUrlOrNull()?.host ?: return null
            text = text.lowercase().trimEnd('.')
            val wildcard = text.startsWith("*.")
            val name = if (wildcard) text.removePrefix("*.") else text
            if (name.isEmpty() || (wildcard && '.' !in name)) return null
            // HttpUrl's own host form (IDN to punycode, a typed port or path dropped), so it
            // compares with the host web_fetch sees after the same normalisation.
            val url = "https://$name/".toHttpUrlOrNull() ?: return null
            if (wildcard && !wildcardSuffixAllowed(url)) return null
            return if (wildcard) "*.${url.host}" else url.host
        }

        /**
         * `*.x` (normalised) when [raw] is a star that is a well-formed host but too broad to
         * bind a key to: a public suffix, a single label, or a [MULTI_TENANT] domain. Else null.
         */
        fun broadWildcard(raw: String): String? {
            val text = raw.trim().lowercase().trimEnd('.')
            if (!text.startsWith("*.")) return null
            val url = "https://${text.removePrefix("*.")}/".toHttpUrlOrNull() ?: return null
            return if ('.' !in url.host || !wildcardSuffixAllowed(url)) "*.${url.host}" else null
        }

        /**
         * Registrable domains with public suffixes below them, where anyone can make a site a
         * few labels down. The public suffix list tells a name's registrable domain, not what
         * lies below a name, so a star over one of these is refused by name; [hostAllowed]
         * catches any other at fetch time.
         */
        private val MULTI_TENANT = setOf(
            "amazonaws.com", "googleapis.com", "cloudfront.net", "azurewebsites.net", "herokuapp.com", "appspot.com",
        )

        /**
         * True when [url]'s host has a registrable domain (the public suffix list knows it) and
         * that domain is not a [MULTI_TENANT] one.
         */
        private fun wildcardSuffixAllowed(url: HttpUrl): Boolean {
            val registrable = registrableDomain(url.host) ?: return false
            return registrable !in MULTI_TENANT
        }

        private fun registrableDomain(host: String): String? = try {
            "https://$host/".toHttpUrlOrNull()?.topPrivateDomain()
        } catch (e: IllegalStateException) {
            // The bundled list could not be read: refuse the wildcard rather than guess.
            Log.w(TAG, "Public suffix list unavailable; wildcard refused", e)
            null
        }

        /**
         * True when [host] is one of [hosts] exactly, or a subdomain of one of its `*.suffix`
         * entries whose registrable domain is the suffix or above it: a site under a public
         * suffix below the star (`anyone.s3.amazonaws.com` under `*.amazonaws.com`) is someone
         * else's.
         */
        fun hostAllowed(hosts: List<String>, host: String): Boolean {
            val h = host.lowercase().trimEnd('.')
            return hosts.any { pattern ->
                if (pattern.startsWith("*.")) {
                    val suffix = pattern.removePrefix("*.")
                    h.endsWith(".$suffix") && registrableDomain(h)?.let { suffix == it || suffix.endsWith(".$it") } == true
                } else {
                    pattern == h
                }
            }
        }
    }
}

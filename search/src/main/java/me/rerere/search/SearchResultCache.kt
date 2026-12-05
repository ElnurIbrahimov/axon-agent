package me.rerere.search

import kotlinx.serialization.json.JsonObject
import kotlin.uuid.Uuid

/**
 * Process-lifetime LRU cache for successful, non-empty search results.
 *
 * Deliberate scope rules:
 * - No disk, no cross-restart persistence - same lifetime convention as
 *   [me.rerere.search.net.SearchCircuitBreaker]; all search infrastructure state lives
 *   for the process only.
 * - Only successful results with content are cached - items, or a provider answer with no
 *   items. A genuine empty SERP is a valid answer but is
 *   cheap to re-run, and a cached empty could hide fresh results. Failures and anti-bot
 *   blocks must never serve.
 * - Keys come from [cacheKeyFor] so every call site builds the same shape.
 * - Accepted limit: editing a configured provider keeps its [SearchServiceOptions.id],
 *   so entries keyed on the old options can serve for up to [ttlMillis]. TTL-bounded and
 *   LRU-capped, documented, not chased.
 *
 * Thread-safe: searches run on Dispatchers.IO and calls may overlap.
 */
class SearchResultCache(
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val now: () -> Long = { System.currentTimeMillis() },
) {

    private data class Entry(val result: SearchResult, val storedAt: Long)

    private val entries = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > maxEntries
    }

    /** Returns the stored result, or null when missing / expired. Touches LRU order. */
    @Synchronized
    fun get(key: String): SearchResult? {
        val entry = entries[key] ?: return null
        if (now() - entry.storedAt >= ttlMillis) {
            entries.remove(key)
            return null
        }
        return entry.result
    }

    /** Stores a successful result. Results with no content (no items AND no answer) are ignored by contract. */
    @Synchronized
    fun put(key: String, result: SearchResult) {
        if (result.items.isEmpty() && result.answer.isNullOrBlank()) return
        entries[key] = Entry(result, now())
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    /** Number of live entries. Exists for tests and diagnostics. */
    @Synchronized
    fun size(): Int = entries.size

    companion object {
        /** Duplicate/repeat queries within this window are free. */
        const val DEFAULT_TTL_MILLIS = 10 * 60_000L

        /** LRU capacity; small on purpose (personal use, short TTL). */
        const val DEFAULT_MAX_ENTRIES = 32

        /**
         * Canonical cache key: configured-instance id + result size + a provider-options
         * fingerprint + params with top-level keys sorted (the model may emit the same
         * logical params in varying key order; sorting makes those one key).
         *
         * The fingerprint covers per-provider options (DDG region, SearXNG engines /
         * language / categories / timeRange / safesearch, Tavily depth, custom URLs ...).
         * Editing an existing provider keeps its [Uuid], so without the fingerprint a
         * config edit could serve pre-edit results for up to the TTL (L3-F2).
         * It is a hashCode of the options object: computed in memory, never persisted or
         * logged; a collision would need two options objects sharing a hashCode inside
         * one 10-minute window - accepted, same spirit as the id-edit note above.
         */
        fun cacheKeyFor(
            serviceId: Uuid,
            resultSize: Int,
            params: JsonObject,
            optionsFingerprint: Int,
        ): String {
            // Canonical JSON (sorted keys, escaped values) instead of the raw
            // "k=v&k=v" concatenation: a value containing the serialized form of another
            // parameter used to collide and serve a result fetched for a different query.
            val canonical = JsonObject(
                params.entries.sortedBy { it.key }.associateTo(LinkedHashMap()) { it.key to it.value }
            )
            return "$serviceId:$resultSize:${optionsFingerprint.toUInt().toString(16)}:$canonical"
        }
    }
}

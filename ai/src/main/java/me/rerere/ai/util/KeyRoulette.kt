package me.rerere.ai.util

import android.content.Context
import android.util.Log
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.common.crypto.sha256Hex
import java.io.File
import java.util.concurrent.Executors

private const val TAG = "KeyRoulette"

interface KeyRoulette {
    /**
     * Pick an API key. [affinityKey] (Phase 11.4) is a stable per-conversation token -
     * when supplied and several keys are configured, the choice is deterministic so one
     * conversation keeps hitting one account and provider-side prompt caches (e.g.
     * DeepSeek context caching, which is per account) can actually accumulate a hit.
     * Random/LRU rotation made every request land on a different, cold prefix.
     */
    fun next(keys: String, providerId: String = "", affinityKey: String? = null): String

    /**
     * Report that [key] just failed for [providerId] (401/402/403/429).
     * The key is excluded from selection for [ttlMs], so a conversation pinned to a dead
     * or quota-exhausted account rotates to a working one instead of failing forever.
     * Failures are keyed by hash, never raw key material, and shared by every roulette
     * instance serving the same provider.
     */
    fun markFailed(providerId: String, key: String, ttlMs: Long) {
        FailedKeyStore.mark(providerId, key, System.currentTimeMillis() + ttlMs)
    }

    companion object {
        fun default(): KeyRoulette = DefaultKeyRoulette()

        /**
         * LRU 轮询，持久化存储到 cacheDir/lru_key_roulette.json
         * 通过 providerId 区分同类型的多个 provider 实例，在 next() 调用时传入
         */
        fun lru(context: Context): KeyRoulette = LruKeyRoulette(context)
    }
}

private val SPLIT_KEY_REGEX = "[\\s,]+".toRegex() // 空格换行和逗号

// Hex SHA-256 of a key; the only form persisted to disk (LRU cache and
// failure registry both store hashes, never raw credentials). The implementation now lives
// in :common (refinement pass 2026-10-21) so the app and local-llm copy cannot drift.

/** True for the 64-hex form [sha256Hex] produces (used to migrate legacy raw-key files). */
private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")

/** UI-facing splitter: one provider "key" field can hold several keys. */
fun splitApiKeys(key: String): List<String> = splitKey(key)

private fun splitKey(key: String): List<String> {
    return key
        .split(SPLIT_KEY_REGEX)
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .distinct()
}

private class DefaultKeyRoulette : KeyRoulette {
    override fun next(keys: String, providerId: String, affinityKey: String?): String {
        val keyList = splitKey(keys)
        if (keyList.isEmpty()) return keys
        // Skip keys that recently failed auth/quota (memory-only here -
        // this implementation has no context to persist the failure file to).
        val selectable = FailedKeyStore.filter(providerId, keyList, System.currentTimeMillis())
        if (affinityKey != null && selectable.size > 1) {
            // Cache affinity: deterministic per conversation (see the interface KDoc).
            // The index is computed over the FILTERED list so a dead pinned account
            // rotates away instead of being re-selected on every retry.
            return selectable[Math.floorMod(affinityKey.hashCode(), selectable.size)]
        }
        return selectable.random()
    }
}

private const val LRU_CACHE_FILE = "lru_key_roulette.json"
private const val EXPIRE_DURATION_MS = 24 * 60 * 60 * 1000L // 1 天

// 全局文件锁，防止多个 provider 实例并发读写同一文件
private object LruFileLock

// 文件结构: Map<providerId, Map<sha256(apiKey), lastUsedTimestamp>>
private typealias LruCache = Map<String, Map<String, Long>>

// In-memory mirror of the last known persisted state, guarded by LruFileLock. There
// can be one LruKeyRoulette instance per provider (Claude, OpenAI, Google, ...), all
// sharing the same on-disk file, so this has to be shared at file scope — not a field
// on the class — for next() calls on different instances to stay read-after-write
// consistent with each other without re-reading the file on every call.
private var memoryCache: LruCache? = null

// next() used to write the LRU cache to disk synchronously on every call, blocking
// whichever thread built the request (streamText's callbackFlow body isn't always on
// Dispatchers.IO). The selection itself must stay synchronous — next() returns the
// chosen key immediately, callers need it right away — but the disk write doesn't need
// to happen before next() returns. Route it through a single-threaded executor so
// writes still land in call order (submission happens inside the synchronized block,
// i.e. in the same order calls to next() were serialized) without blocking next()
// itself on file I/O.
private val writeExecutor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "LruKeyRoulette-writer").apply { isDaemon = true }
}

private class LruKeyRoulette(
    private val context: Context,
) : KeyRoulette {

    init {
        // Route failed-key persistence beside the LRU cache.
        FailedKeyStore.attach(context)
    }

    override fun next(keys: String, providerId: String, affinityKey: String?): String {
        val keyList = splitKey(keys)
        if (keyList.isEmpty()) return keys

        // Skip keys that recently failed auth/quota. Applied BEFORE the
        // affinity pick so a conversation pinned to a dead account rotates away instead
        // of being re-selected by every retry.
        val selectable = FailedKeyStore.filter(providerId, keyList, System.currentTimeMillis())

        if (affinityKey != null && selectable.size > 1) {
            // Cache affinity wins over rotation: without it, alternating keys can never
            // accumulate a prompt-cache hit (each account sees every other request).
            // No LRU bookkeeping for the affined path - the selection is deterministic.
            return selectable[Math.floorMod(affinityKey.hashCode(), selectable.size)]
        }

        synchronized(LruFileLock) {
            val now = System.currentTimeMillis()
            val allCache = (memoryCache ?: loadCache()).toMutableMap()

            // The cache is keyed by SHA-256 of the key (like
            // FailedKeyStore): the persisted file must never hold raw credentials.
            val selectableByHash = selectable.associateBy(::sha256Hex)

            // 取本 provider 的记录，过滤掉已过期条目和不在当前 key 列表中的条目
            val providerCache = (allCache[providerId] ?: emptyMap())
                .filter { (hash, lastUsed) -> hash in selectableByHash && now - lastUsed < EXPIRE_DURATION_MS }
                .toMutableMap()

            // 优先选从未使用的 key，否则选最久未使用的（failed keys were excluded above）
            val selected = selectable.firstOrNull { sha256Hex(it) !in providerCache }
                ?: providerCache.filterKeys { it in selectableByHash }.minByOrNull { it.value }
                    ?.key?.let { selectableByHash[it] }
                ?: selectable.first()

            providerCache[sha256Hex(selected)] = now
            allCache[providerId] = providerCache

            // 清理整个 provider 条目均已过期的记录
            allCache.entries.removeIf { (id, cache) ->
                id != providerId && cache.values.all { now - it >= EXPIRE_DURATION_MS }
            }

            memoryCache = allCache
            writeExecutor.execute { saveCache(allCache) }
            return selected
        }
    }

    private fun loadCache(): LruCache {
        return try {
            val file = File(context.cacheDir, LRU_CACHE_FILE)
            if (!file.exists()) return emptyMap()
            // Files written before the hashing change keyed entries by raw
            // API key; re-key them on read so the next save rewrites the file hash-only.
            Json.decodeFromString<LruCache>(file.readText()).mapValues { (_, providerCache) ->
                providerCache.mapKeys { (stored, _) ->
                    if (SHA256_HEX_REGEX.matches(stored)) stored else sha256Hex(stored)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "loadCache: failed to read LRU key cache, starting empty", e)
            emptyMap()
        }
    }

    private fun saveCache(cache: LruCache) {
        try {
            File(context.cacheDir, LRU_CACHE_FILE).writeText(Json.encodeToString(cache))
        } catch (e: Exception) {
            Log.w(TAG, "saveCache: failed to persist LRU key cache", e)
        }
    }
}

private const val FAILURE_CACHE_FILE = "key_roulette_failures.json"

private const val FAILED_KEY_AUTH_TTL_MS = 30 * 60 * 1000L
private const val FAILED_KEY_QUOTA_TTL_MS = 5 * 60 * 1000L

/**
 * TTL for parking a failed key, by HTTP status. 401 and 402 park the key for 30 minutes
 * (a revoked/expired or unpaid key rarely heals sooner, and retrying it on every request
 * re-pins the conversation to it); quota exhaustion (429) for 5 minutes (limits reset on a
 * much shorter cadence). 403 also gets only 5 minutes: "forbidden" often concerns one model,
 * one region or one message rather than the key, and the park applies to every model of the
 * provider. A truly dead key still rotates away and is merely re-tried every 5 minutes.
 * Any other status says nothing about the KEY itself.
 */
internal fun failedKeyTtlMsFor(httpStatus: Int): Long? = when (httpStatus) {
    401, 402 -> FAILED_KEY_AUTH_TTL_MS
    403, 429 -> FAILED_KEY_QUOTA_TTL_MS
    else -> null
}

/** Park [key] for the TTL its [httpStatus] implies, when it implies one. Search engines call it too. */
fun KeyRoulette.markFailedForHttpStatus(providerId: String, key: String, httpStatus: Int) {
    failedKeyTtlMsFor(httpStatus)?.let { ttl -> markFailed(providerId, key, ttl) }
}

/**
 * Shared failed-key registry: every roulette instance serving the same
 * provider list coordinates through this (mirrors [memoryCache]). A key that failed for
 * a provider must be skipped by the NEXT selection, whichever instance makes it. Keyed
 * by providerId + SHA-256 of the key, so the persisted file never holds raw credentials;
 * stored beside the LRU cache when a context is available, memory-only otherwise (the
 * context-less default roulette and unit tests).
 */
/**
 * Failure registry (hash-only persistence). Public so the
 * provider UI reads park status from it; writes still go through [KeyRoulette.markFailed].
 */
object FailedKeyStore {
    // Map<providerId, Map<keyHash, failedUntilEpochMs>>
    private var memory: Map<String, Map<String, Long>>? = null
    private var file: File? = null

    fun attach(context: Context) {
        synchronized(LruFileLock) {
            if (file == null) {
                file = File(context.cacheDir, FAILURE_CACHE_FILE)
                memory = null // re-read on next use - another process may have written it
            }
        }
    }

    /** The subset of [keys] selectable right now; every key failed -> fall back to all. */
    fun filter(providerId: String, keys: List<String>, now: Long): List<String> {
        synchronized(LruFileLock) {
            val failed = current()[providerId] ?: return keys
            val selectable = keys.filter { key -> (failed[keyHash(key)] ?: 0L) <= now }
            return selectable.ifEmpty { keys }
        }
    }

    fun mark(providerId: String, key: String, failedUntilEpochMs: Long) {
        synchronized(LruFileLock) {
            val cache = current().toMutableMap()
            val provider = (cache[providerId] ?: emptyMap()).toMutableMap()
            val now = System.currentTimeMillis()
            // Prune whatever has already recovered so the file cannot grow forever.
            provider.entries.removeIf { (_, until) -> until <= now }
            provider[keyHash(key)] = failedUntilEpochMs
            cache[providerId] = provider
            memory = cache
            file?.let { target -> writeExecutor.execute { save(target, cache) } }
        }
    }

    /**
     * Read-only view for the provider card: raw key -> parked-until epoch
     * (0 = selectable). Never exposes hashes; the caller already holds the raw keys.
     */
    fun parkedUntil(providerId: String, keys: List<String>, now: Long = System.currentTimeMillis()): Map<String, Long> {
        synchronized(LruFileLock) {
            val failed = current()[providerId] ?: return keys.associateWith { 0L }
            return keys.associateWith { key -> (failed[keyHash(key)] ?: 0L).takeIf { it > now } ?: 0L }
        }
    }

    /** Test hook: drop all in-process failure state. */
    fun resetForTest() {
        synchronized(LruFileLock) {
            memory = emptyMap()
            file = null
        }
    }

    private fun current(): Map<String, Map<String, Long>> =
        memory ?: load().also { memory = it }

    private fun load(): Map<String, Map<String, Long>> {
        val target = file ?: return emptyMap()
        return try {
            if (!target.exists()) return emptyMap()
            Json.decodeFromString(target.readText())
        } catch (e: Exception) {
            Log.w(TAG, "failedKeyStore: read failed, starting empty", e)
            emptyMap()
        }
    }

    private fun save(target: File, cache: Map<String, Map<String, Long>>) {
        try {
            target.writeText(Json.encodeToString(cache))
        } catch (e: Exception) {
            Log.w(TAG, "failedKeyStore: write failed", e)
        }
    }

    private fun keyHash(key: String): String = sha256Hex(key)
}

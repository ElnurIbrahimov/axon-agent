package me.rerere.rikkahub.data.ai.metadata

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Process-wide mirror of the latest metadata cache, for call sites that cannot take a
 * constructor dependency (static Settings extensions, value classes on hot paths). Written
 * only by [ModelMetadataStore]; empty until the first successful refresh.
 */
object ModelMetadataRuntime {
    @Volatile
    var cache: ModelMetadataCache = ModelMetadataCache.EMPTY
}

/**
 * Disk cache for the models.dev projection with last-good semantics: a failed refresh keeps
 * the previous document, and a missing/corrupt file boots empty. Enrichment consumers treat
 * a null lookup as "unknown" and keep their existing defaults.
 */
class ModelMetadataStore(
    private val client: ModelMetadataSource,
    private val file: File,
    private val onError: (String, Throwable) -> Unit = { _, _ -> },
    private val clock: () -> Long = System::currentTimeMillis,
    /** Runs after a successful refresh with the snapshot it replaced (the app reprices models). */
    private val onRefreshed: suspend (previous: ModelMetadataCache, latest: ModelMetadataCache) -> Unit = { _, _ -> },
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val mutex = Mutex()
    private val _cache = MutableStateFlow(load())
    val cache: StateFlow<ModelMetadataCache> = _cache.asStateFlow()

    init {
        ModelMetadataRuntime.cache = _cache.value
    }

    fun isStale(maxAgeMs: Long = STALE_AFTER_MS): Boolean {
        val current = _cache.value
        return current.entries.isEmpty() || (clock() - current.fetchedAt) > maxAgeMs
    }

    /**
     * Fetches entries for the given provider display names and replaces the cache on
     * success. Returns the number of entries stored; on failure the previous cache (and
     * runtime mirror) stays untouched.
     */
    suspend fun refresh(providerNames: List<String>): Result<Int> = mutex.withLock {
        val keys = ModelsDevProviderMap.keysForProviders(providerNames)
        if (keys.isEmpty()) {
            return Result.failure(IllegalStateException("No configured provider maps to models.dev"))
        }
        return try {
            val entries = client.fetch(keys)
            val next = ModelMetadataCache(fetchedAt = clock(), entries = entries)
            val previous = _cache.value
            publish(next)
            persist(next)
            try {
                onRefreshed(previous, next)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError("reprice", e)
            }
            Result.success(entries.size)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onError("refresh", e)
            Result.failure(e)
        }
    }

    /** Convenience: the cache as seen by [ModelMetadataRuntime] right now. */
    fun current(): ModelMetadataCache = _cache.value

    private fun publish(next: ModelMetadataCache) {
        _cache.value = next
        ModelMetadataRuntime.cache = next
    }

    private fun load(): ModelMetadataCache = try {
        if (file.isFile) {
            json.decodeFromString(ModelMetadataCache.serializer(), file.readText())
        } else {
            ModelMetadataCache.EMPTY
        }
    } catch (e: Exception) {
        onError("load", e)
        ModelMetadataCache.EMPTY
    }

    private fun persist(snapshot: ModelMetadataCache) {
        try {
            file.parentFile?.mkdirs()
            val bytes = json.encodeToString(ModelMetadataCache.serializer(), snapshot)
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(bytes)
            if (!tmp.renameTo(file)) {
                file.writeText(bytes)
                tmp.delete()
            }
        } catch (e: Exception) {
            onError("persist", e)
        }
    }

    companion object {
        const val STALE_AFTER_MS: Long = 7L * 24 * 60 * 60 * 1000
    }
}

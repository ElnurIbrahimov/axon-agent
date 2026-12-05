package me.rerere.rikkahub.data.ai.memory

import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.provider.EmbeddingGenerationParams
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.service.resolveEmbeddingModel

/** Wire-up round - FloatArray <-> BLOB codecs (little-endian, 4 bytes per value). */
internal fun encodeFloats(values: FloatArray): ByteArray {
    val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
    values.forEach { buffer.putFloat(it) }
    return buffer.array()
}

internal fun decodeFloats(bytes: ByteArray): FloatArray {
    val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val out = FloatArray(bytes.size / 4)
    for (i in out.indices) out[i] = buffer.float
    return out
}

/** Cosine similarity; 0.0 for empty/mismatched/zero vectors (never NaN). */
internal fun cosineSimilarity(a: FloatArray, b: FloatArray): Double {
    if (a.isEmpty() || a.size != b.size) return 0.0
    var dot = 0.0
    var normA = 0.0
    var normB = 0.0
    for (i in a.indices) {
        dot += a[i] * b[i]
        normA += a[i].toDouble() * a[i]
        normB += b[i].toDouble() * b[i]
    }
    if (normA == 0.0 || normB == 0.0) return 0.0
    return dot / (sqrt(normA) * sqrt(normB))
}

/**
 * Wire-up round - embeds memory content for semantic recall. Best-effort everywhere:
 * no embedding model configured = every call is a structured no-op (recency fallback
 * covers recall, writes skip embedding). Failures log and never break the caller.
 *
 * Reachable through [EmbeddingGateway]; JVM tests fake the interface instead.
 */
class MemoryEmbeddingService(
    private val memoryDAO: MemoryDAO,
    private val settingsStore: SettingsStore,
    private val providerManager: ProviderManager,
) : EmbeddingGateway {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * One backfill at a time. Recall never waits on it: provider calls run under no lock the
     * query path takes (they used to share one mutex, so a recall waited out a background
     * embed or a whole backfill batch, up to the 20 s call timeout each).
     */
    private val backfillMutex = Mutex()

    /** (memory id, text) embeds in flight: the same text is never sent twice at once. */
    private val inFlight: MutableSet<Pair<Int, String>> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Guards [queryCache] only; held for a map read or write, never across a call. */
    private val cacheLock = Any()

    /**
     * Small query cache so a chat turn never embeds the same query twice.
     * Entries are keyed by (modelId, query): a hit from a previous embedding model must not
     * outlive a model/provider change, and resolution happens BEFORE any cache read so a
     * cached vector is never returned while no model resolves.
     */
    private val queryCache = object : LinkedHashMap<String, FloatArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>): Boolean =
            size > 32
    }

    companion object {
        private const val TAG = "MemoryEmbedding"
        const val BACKFILL_BATCH = 64

        /**
         * Full-protocol round - every embedding provider call is bounded: with a hung
         * provider (or the 10-minute shared HTTP read timeout) one stuck call stalled recall
         * ahead of generation for up to ~10 minutes. Recall also has its own, shorter budget
         * (MemoryRepository.RECALL_EMBED_BUDGET_MS).
         */
        private const val EMBED_TIMEOUT_MS = 20_000L

        /** Provider calls one backfill pass may make while splitting a refused batch. */
        private const val MAX_BACKFILL_CALLS = 16

        /** Bounded pages so a large store heals over several launches. */
        private const val MAX_BOOT_BACKFILL_PAGES = 8
    }

    /** Fire-and-forget: embed a freshly written/edited memory. */
    override fun enqueue(memoryId: Int, content: String) {
        if (content.isBlank()) return
        scope.launch {
            runCatching { embedAndStore(memoryId, content) }
                .onFailure { Log.w(TAG, "embed failed for memory $memoryId", it) }
        }
    }

    /** Embed one memory and persist the blob + model id. False = skipped/failed. */
    suspend fun embedAndStore(memoryId: Int, content: String): Boolean {
        val job = memoryId to content
        if (!inFlight.add(job)) return false
        try {
            return embedAndStoreOnce(memoryId, content)
        } finally {
            inFlight.remove(job)
        }
    }

    private suspend fun embedAndStoreOnce(memoryId: Int, content: String): Boolean {
        val target = resolveTarget() ?: return false
        val vector = runCatching {
            withTimeoutOrNull(EMBED_TIMEOUT_MS) {
                providerManager.getProviderByType(target.second)
                    .generateEmbedding(target.second, EmbeddingGenerationParams(model = target.first, input = listOf(content)))
                    .embeddings.firstOrNull()?.toFloatArray()
            }
        }.getOrElse { e ->
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "embedding call failed", e)
            EmbeddingHealth.failed(e)
            null
        } ?: return false
        EmbeddingHealth.succeeded()
        // The row may have been edited (or deleted) while the embedding
        // call was in flight; a vector computed for replaced text must never be stored.
        // An edit clears the blob and enqueues a fresh job, so the skip hands ownership
        // to the newer text's own embedding.
        val current = memoryDAO.getMemoryById(memoryId)
        if (!shouldStoreEmbedding(current?.content, content)) {
            Log.i(TAG, "embed skipped for memory $memoryId: content changed while embedding")
            return false
        }
        memoryDAO.updateEmbedding(memoryId, encodeFloats(vector), target.first.modelId)
        return true
    }

    /** Embed a query string (cached). Null = no embedding model / failure. */
    override suspend fun embedText(text: String): FloatArray? {
        if (text.isBlank()) return null
        val target = resolveTarget() ?: return null
        val cacheKey = queryCacheKey(target.first.modelId, text)
        synchronized(cacheLock) { queryCache[cacheKey] }?.let { return it }
        val vector = runCatching {
            withTimeoutOrNull(EMBED_TIMEOUT_MS) {
                providerManager.getProviderByType(target.second)
                    .generateEmbedding(target.second, EmbeddingGenerationParams(model = target.first, input = listOf(text)))
                    .embeddings.firstOrNull()?.toFloatArray()
            }
        }.getOrElse { e ->
            // A recall that ran out of time cancels this call; that is not a failure to log.
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "query embedding failed", e)
            EmbeddingHealth.failed(e)
            null
        } ?: return null
        EmbeddingHealth.succeeded()
        synchronized(cacheLock) { queryCache[cacheKey] = vector }
        return vector
    }

    /** Composite cache key: vectors never outlive the model that made them. */
    private fun queryCacheKey(modelId: String, text: String): String = "$modelId\u0000$text"

    /** The model id current recall/search vectors come from, null when none resolves. */
    override suspend fun currentModelId(): String? = resolveTarget()?.first?.modelId

    /**
     * Embed up to [batchSize] rows that need a vector - never-embedded, or embedded by a
     * different model than the one resolved now - in one provider call
     * (aligned by index). Returns how many rows stored their vector.
     */
    /**
     * Bounded boot sweep mirroring the message-side backfill: after a model
     * switch, recall silently degrades to lexical/recency until the user finds "Re-index";
     * this re-embeds a bounded batch per launch so vectors heal on their own.
     */
    fun scheduleBackfillOnStart() {
        scope.launch {
            runCatching {
                var pages = 0
                while (pages < MAX_BOOT_BACKFILL_PAGES) {
                    val stored = backfill(BACKFILL_BATCH)
                    if (stored == 0) break
                    pages++
                }
            }.onFailure { Log.w(TAG, "memory embedding boot backfill failed", it) }
        }
    }

    override suspend fun backfill(batchSize: Int): Int =
        when (val outcome = backfillDetailed(batchSize)) {
            is me.rerere.rikkahub.data.ai.memory.EmbeddingGateway.BackfillOutcome.Stored -> outcome.count
            else -> 0
        }

    /**
     * Detailed variant: [EmbeddingGateway.BackfillOutcome.CallFailed] for
     * provider failures/timeouts and mismatched batches (the two silent-zero paths), so
     * the re-index surface stops reporting "nothing to re-index" on a broken call.
     */
    override suspend fun backfillDetailed(batchSize: Int): me.rerere.rikkahub.data.ai.memory.EmbeddingGateway.BackfillOutcome = backfillMutex.withLock {
        val target = resolveTarget()
            ?: return@withLock me.rerere.rikkahub.data.ai.memory.EmbeddingGateway.BackfillOutcome.NothingNeeded
        val rows = memoryDAO.getMemoriesNeedingEmbedding(target.first.modelId, batchSize)
        if (rows.isEmpty()) return@withLock me.rerere.rikkahub.data.ai.memory.EmbeddingGateway.BackfillOutcome.NothingNeeded
        var stored = 0
        val pass = bisectEmbed(
            rows,
            maxCalls = MAX_BACKFILL_CALLS,
            call = { batch ->
                withTimeoutOrNull(EMBED_TIMEOUT_MS) {
                    providerManager.getProviderByType(target.second)
                        .generateEmbedding(
                            target.second,
                            EmbeddingGenerationParams(model = target.first, input = batch.map { it.content }),
                        )
                        .embeddings.map { it.toFloatArray() }
                }
            },
            onVectors = { batch, vectors ->
                batch.forEachIndexed { index, row ->
                    // Same guard as embedAndStore: a row edited during the call gets its skip
                    // here and is re-queued by the next pass instead of storing a vector for
                    // text it no longer carries.
                    val current = memoryDAO.getMemoryById(row.id)
                    if (!shouldStoreEmbedding(current?.content, row.content)) return@forEachIndexed
                    memoryDAO.updateEmbedding(row.id, encodeFloats(vectors[index]), target.first.modelId)
                    stored++
                }
            },
        )
        if (pass.succeeded == 0) {
            EmbeddingHealth.failed(pass.lastError)
            return@withLock me.rerere.rikkahub.data.ai.memory.EmbeddingGateway.BackfillOutcome.CallFailed(pass.lastError)
        }
        EmbeddingHealth.succeeded()
        // The provider took other rows in this pass, so the ones it refused on their own are
        // refused for what they say: they are skipped until edited or the model changes.
        pass.refused.forEach { row ->
            Log.w(TAG, "embedding refused for memory ${row.id}; skipped until it is edited")
            memoryDAO.updateEmbedding(row.id, null, embedRefusedMarker(target.first.modelId))
        }
        me.rerere.rikkahub.data.ai.memory.EmbeddingGateway.BackfillOutcome.Stored(stored)
    }

    private suspend fun resolveTarget(): Pair<me.rerere.ai.provider.Model, me.rerere.ai.provider.ProviderSetting>? {
        // Load-guarded read (placeholder would resolve no model).
        val settings = settingsStore.settingsFlowRaw.first()
        val model = resolveEmbeddingModel(settings) ?: return null
        val provider = model.findProvider(settings.providers) ?: return null
        return model to provider
    }
}

/**
 * How the last embedding call went, for the memory page's "Meaning search" line: the error of the
 * newest failed call, cleared by the next one that works. A failing key or model used to leave
 * recall on keywords with nothing on screen saying so. Process-scoped, like [MemoryReceipts].
 */
object EmbeddingHealth {
    private val failure = MutableStateFlow<String?>(null)

    /** The newest failure in a few plain words (secrets masked), or null while calls work. */
    val lastFailure: StateFlow<String?> = failure.asStateFlow()

    fun failed(error: Throwable?) {
        val text = error?.message?.takeIf { it.isNotBlank() } ?: error?.javaClass?.simpleName ?: "no answer in time"
        failure.value = me.rerere.rikkahub.utils.SecretRedaction.redactText(text).replace(Regex("\\s+"), " ").take(FAILURE_CHARS)
    }

    fun succeeded() {
        failure.value = null
    }

    private const val FAILURE_CHARS = 160
}

/**
 * A vector computed for CAPTURED text may only be stored while the row
 * still carries that text: the row may be edited (or deleted) while the embedding call is
 * in flight, and ranking against a vector of replaced text is worse than no vector at all.
 * A content edit clears the blob and enqueues a fresh job, so the skip hands ownership over.
 */
internal fun shouldStoreEmbedding(current: String?, captured: String): Boolean = current == captured

/**
 * Stored in embedding_model (with no vector) for a row the provider refused under [modelId]; the
 * backfill query skips it. An edit clears the column, and another model tries it again.
 */
internal fun embedRefusedMarker(modelId: String): String = "embed_failed:$modelId"

internal class BisectOutcome<R>(val succeeded: Int, val refused: List<R>, val lastError: Throwable?)

/**
 * Embeds [rows] in as few calls as the provider allows. A batch the provider refuses (one row
 * too long, one it rejects) used to fail the whole batch on every pass, and because a batch is
 * the first rows by id, nothing after them was ever embedded. A refused batch is now split in
 * halves until each refused row stands alone in [BisectOutcome.refused]. [call] returns null
 * for a timeout, which ends the pass (the provider is slow, not picky); at most [maxCalls] calls.
 */
internal suspend fun <R> bisectEmbed(
    rows: List<R>,
    maxCalls: Int,
    call: suspend (List<R>) -> List<FloatArray>?,
    onVectors: suspend (List<R>, List<FloatArray>) -> Unit,
): BisectOutcome<R> {
    var calls = 0
    var succeeded = 0
    var stopped = false
    var lastError: Throwable? = null
    val refused = mutableListOf<R>()
    suspend fun embed(batch: List<R>) {
        if (stopped || batch.isEmpty()) return
        if (calls >= maxCalls) {
            stopped = true
            return
        }
        calls++
        val vectors = try {
            call(batch) ?: run {
                Log.w("MemoryEmbedding", "backfill embedding call timed out; the next pass retries")
                stopped = true
                return
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("MemoryEmbedding", "backfill embedding call failed for ${batch.size} rows", e)
            lastError = e
            null
        }
        if (vectors != null && vectors.size == batch.size) {
            succeeded++
            onVectors(batch, vectors)
            return
        }
        if (vectors != null) {
            // A provider that returns fewer vectors than inputs would align the tail against
            // the wrong rows: never store a short batch.
            Log.w("MemoryEmbedding", "embedding batch size mismatch: ${vectors.size} != ${batch.size}")
            lastError = IllegalStateException("embedding batch size mismatch")
        }
        if (batch.size == 1) {
            refused += batch.single()
            return
        }
        val half = batch.size / 2
        embed(batch.subList(0, half))
        embed(batch.subList(half, batch.size))
    }
    embed(rows)
    return BisectOutcome(succeeded, refused, lastError)
}

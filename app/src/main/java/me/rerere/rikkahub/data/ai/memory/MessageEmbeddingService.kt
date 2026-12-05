package me.rerere.rikkahub.data.ai.memory

import android.util.Log
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.provider.EmbeddingGenerationParams
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.db.dao.MessageEmbeddingDao
import me.rerere.rikkahub.data.db.entity.MessageEmbeddingEntity
import me.rerere.rikkahub.data.db.fts.FtsRow
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.db.fts.extractFtsText
import me.rerere.common.crypto.sha256Hex
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.allNodes
import me.rerere.rikkahub.service.resolveEmbeddingModel

/** One message queued for embedding. */
internal data class MessageEmbedRow(
    val messageId: String,
    val conversationId: String,
    val text: String,
    /**
     * The message's own time (epoch ms) when the
     * row came from a live conversation; null from the FTS repair backfill, which only
     * knows the conversation-level time.
     */
    val messageAt: Long? = null,
)

/** Current conversation rows that deserve an embedding (short ones are noise, not recall). */
/** Ids present in the cache that the conversation no longer contains. */
internal fun staleEmbeddingIds(existing: List<String>, keep: Set<String>): List<String> =
    existing.filterNot { it in keep }

/**
 * The boot backfill only embeds messages the 90-day search window can
 * still serve; rows whose conservative time is missing or older are skipped rather than
 * embedded blind (an old row would never be returned anyway).
 */
internal fun withinBackfillWindow(messageAt: Long?, cutoff: Long): Boolean =
    messageAt != null && messageAt >= cutoff

internal fun messageEmbedRows(conversation: Conversation): List<MessageEmbedRow> =
    conversation.messageNodes
        .flatMap { it.messages }
        .mapNotNull { message ->
            val text = message.extractFtsText().trim().take(MessageEmbeddingService.MAX_EMBED_CHARS)
            if (text.length < MessageEmbeddingService.MIN_EMBED_CHARS) {
                null
            } else {
                MessageEmbedRow(
                    messageId = message.id.toString(),
                    conversationId = conversation.id.toString(),
                    text = text,
                    messageAt = message.createdAt.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds(),
                )
            }
        }
        .distinctBy { it.messageId }

/**
 * SOTA round - message embeddings for semantic search. Twin of [MemoryEmbeddingService]:
 * best-effort everywhere, structured no-op without an embedding model, failures log and
 * never break the caller. Derived data: regenerable at any time from `message_node`, it
 * rides the whole-DB backup snapshots like every table in rikka_hub.db.
 *
 * Population: embed-on-write (right after the FTS sync) + a bounded backfill sweep over
 * [message_fts]. Ranking: cosine against the cached query vector, 90-day window (the LRU
 * `since` scan is capped in SQL, see [MessageEmbeddingDao.since]).
 */
class MessageEmbeddingService(
    private val messageEmbeddingDao: MessageEmbeddingDao,
    private val messageFtsManager: MessageFtsManager,
    private val settingsStore: SettingsStore,
    private val providerManager: ProviderManager,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    /** Query cache keyed by (modelId, query); never returns a vector while no model resolves. */
    private val queryCache = object : LinkedHashMap<String, FloatArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>): Boolean =
            size > 32
    }

    companion object {
        private const val TAG = "MessageEmbedding"
        const val MIN_EMBED_CHARS = 12
        const val MAX_EMBED_CHARS = 4_000
        const val EMBED_BATCH = 32
        const val BACKFILL_BATCH = 64

        /** Delete-by-id chunk size, well under SQLite's 999 bind-variable limit. */
        internal const val EMBED_DELETE_CHUNK = 400

        /** Full-protocol round - bound every provider embedding call (see message twin). */
        private const val EMBED_TIMEOUT_MS = 20_000L
        private const val SEMANTIC_WINDOW_MS = 90L * 24 * 60 * 60 * 1000
        private const val SEMANTIC_MIN_SCORE = 0.30
        /** Full-protocol round - upper bound on rows decoded per semantic query (SQL LIMIT). */
        internal const val SEMANTIC_SCAN_LIMIT = 4_000
        /** Boot backfill pages per launch (BACKFILL_BATCH each); the next launch continues. */
        private const val MAX_BOOT_BACKFILL_PAGES = 8
    }

    /** Fire-and-forget: embed the conversation's new/edited messages (hash filter inside). */
    /**
     * Per-process messageId -> text_hash cache: embed-on-save runs at streaming
     * frequency, and the old path ran a FULL-TABLE hashesByMessageId() SELECT on every save
     * (plus hashed the whole conversation). Seeded lazily once; kept in sync on writes and
     * conversation deletes.
     */
    private val knownHashes = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val hashSeeded = java.util.concurrent.atomic.AtomicBoolean(false)

    private suspend fun ensureHashesSeeded() {
        if (hashSeeded.get()) return
        if (!hashSeeded.compareAndSet(false, true)) return
        runCatching {
            // The cached value includes the MODEL (L07): with the text hash
            // alone, a row embedded under a previous model still matched and was never
            // re-embedded, while the serving query filters by the current model - those
            // messages silently vanished from semantic search after a model switch.
            messageEmbeddingDao.hashesByMessageId().forEach {
                knownHashes[it.messageId] = modelHashKey(it.model, it.textHash)
            }
        }.onFailure {
            hashSeeded.set(false)
            Log.w(TAG, "hash cache seed failed", it)
        }
    }

    /** The model-aware skip key; [hashedText] is the precomputed sha256. */
    private fun modelHashKey(modelId: String, hashedText: String): String =
        modelId + "\u0000" + hashedText

    /**
     * Full reset for the user-facing "Rebuild message index" action: drop
     * every row + the skip cache so the bounded backfill re-embeds everything under the
     * CURRENT model. (deleteAll had zero callers; the rebuild only cleared FTS, and the
     * model-blind skip key then refused to re-embed a single message.)
     */
    suspend fun resetAll() {
        runCatching {
            messageEmbeddingDao.deleteAll()
            knownHashes.clear()
            hashSeeded.set(true)
        }.onFailure { Log.w(TAG, "embedding reset failed", it) }
    }

    fun enqueueConversation(conversation: Conversation) {
        val rows = messageEmbedRows(conversation)
        if (rows.isEmpty()) return
        scope.launch {
            runCatching { embedNewRows(rows) }
                .onFailure { Log.w(TAG, "embed failed for conversation ${conversation.id}", it) }
        }
    }

    /** Cleanup when a conversation is deleted (derived cache, no backup implications). */
    fun forgetConversation(conversationId: String) {
        scope.launch {
            runCatching {
                // Drop the cache entries with the rows (stale hashes would
                // block a later re-embed of the same message ids).
                messageEmbeddingDao.messageIdsForConversation(conversationId)
                    .forEach(knownHashes::remove)
                messageEmbeddingDao.deleteForConversation(conversationId)
            }.onFailure { Log.w(TAG, "forget embeddings failed for $conversationId", it) }
        }
    }

    /**
     * Full-protocol round - drop vectors whose message no longer exists in the
     * conversation. deleteMissingForConversation had zero callers: edits and removals
     * left the 90-day cache growing unbounded (ranking was unaffected - results join
     * through FTS - but file growth was). Fire-and-forget; derived data.
     */
    fun pruneDeletedMessages(conversation: Conversation) {
        val keepIds = embeddingKeepIds(conversation)
        scope.launch {
            runCatching {
                // NOT IN (:keepIds) is one bind variable per id and SQLite's
                // 999 limit (API 26-30) broke big conversations silently; compute the delta
                // and delete by id in chunks well under the limit instead.
                val existing = messageEmbeddingDao.messageIdsForConversation(conversation.id.toString())
                val stale = staleEmbeddingIds(existing, keepIds.toHashSet())
                for (chunk in stale.chunked(EMBED_DELETE_CHUNK)) {
                    messageEmbeddingDao.deleteByMessageIds(chunk)
                    chunk.forEach(knownHashes::remove)
                }
            }.onFailure { Log.w(TAG, "prune stale message embeddings failed", it) }
        }
    }

    /**
     * Full-protocol round - one bounded backfill pass per process start. [backfill] existed
     * but had zero callers: messages indexed before an embedding model was configured (or
     * after an import/restore) never got vectors, so semantic search silently returned
     * only a subset. Paged up to [MAX_BOOT_BACKFILL_PAGES] so a large library does not
     * hold the IO dispatcher; the next launch continues where this one stopped.
     */
    fun scheduleBackfillOnStart() {
        scope.launch {
            // The age sweep runs regardless of model config: rows past the
            // search window are dead weight and must not accumulate forever.
            runCatching {
                val pruned = messageEmbeddingDao.deleteOlderThan(
                    System.currentTimeMillis() - SEMANTIC_WINDOW_MS,
                )
                if (pruned > 0) {
                    Log.i(TAG, "pruned $pruned message embeddings past the semantic window")
                    // The cache can no longer be trusted for deleted rows.
                    knownHashes.clear()
                    hashSeeded.set(false)
                }
            }.onFailure { Log.w(TAG, "embedding age prune failed", it) }
            runCatching {
                // No embedding model set up: nothing to backfill, so no full FTS read either
                // (it loaded up to 20k message texts into memory on every launch).
                if (resolveTarget() == null) return@runCatching
                // One FTS scan for the whole boot pass; pages consume the
                // snapshot newest-first and stop when it is exhausted. Writes landing during
                // the pass are picked up by the next pass on the following launch.
                val ftsRows = messageFtsManager.allRows().asReversed()
                var pages = 0
                while (pages < MAX_BOOT_BACKFILL_PAGES) {
                    if (backfillWithPreloadedRows(ftsRows) == 0) break
                    pages++
                }
            }.onFailure { Log.w(TAG, "boot backfill failed", it) }
        }
    }

    /** Embed up to [batchSize] indexed messages that are missing or stale. */
    suspend fun backfill(batchSize: Int = BACKFILL_BATCH): Int = backfillInternal(batchSize, null)

    /**
     * Boot variant: scan the FTS table ONCE for the whole paged pass (each page
     * used to re-materialize up to 20k rows, up to 8x per launch). [FtsRow] is module-internal,
     * hence the internal entry point.
     */
    internal suspend fun backfillWithPreloadedRows(
        preloadedRows: List<FtsRow>,
        batchSize: Int = BACKFILL_BATCH,
    ): Int = backfillInternal(batchSize, preloadedRows)

    private suspend fun backfillInternal(batchSize: Int, preloadedRows: List<FtsRow>?): Int {
        val target = resolveTarget() ?: return 0
        // Compare against the in-memory cache instead of a full-table SELECT.
        ensureHashesSeeded()
        val cutoff = System.currentTimeMillis() - SEMANTIC_WINDOW_MS
        // Newest-first: the 90-day window can only serve recent messages, and
        // a fresh import used to embed oldest-first (the useful tail waited behind days of
        // backlog). allRows() is insertion-ordered, so reversing approximates newest-first.
        val rows = (preloadedRows ?: messageFtsManager.allRows().asReversed())
            .asSequence()
            // Window first (old rows would be pruned right back), then use
            // the conversation-stamp time so repaired rows do not fall back to refresh time.
            .filter { withinBackfillWindow(it.messageAt, cutoff) }
            .mapNotNull { fts ->
                val text = fts.text.take(MAX_EMBED_CHARS)
                val at = fts.messageAt ?: return@mapNotNull null
                if (text.trim().length < MIN_EMBED_CHARS) null
                else MessageEmbedRow(fts.messageId, fts.conversationId, text, at)
            }
            // Compare model-aware keys (see modelHashKey).
            .filter { knownHashes[it.messageId] != modelHashKey(target.first.modelId, sha256Hex(it.text)) }
            .take(batchSize)
            .toList()
        if (rows.isEmpty()) return 0
        return embedBatch(rows, target)
    }

    /**
     * Semantic arm: message rows ordered by cosine similarity to [query]; empty when no
     * embedding model is configured or nothing relevant is indexed.
     */
    suspend fun searchSemantic(
        query: String,
        limit: Int = 15,
        assistantId: String? = null,
    ): List<MessageSearchResult> {
        if (query.isBlank()) return emptyList()
        val target = resolveTarget() ?: return emptyList()
        val queryVector = embedQuery(query, target) ?: return emptyList()
        val modelId = target.first.modelId
        val candidates = if (assistantId != null) {
            // Scope the CANDIDATE POOL, not the result: ranking then
            // truncation across all assistants used to spend the 15 slots on rows the caller
            // would discard.
            messageEmbeddingDao.sinceForAssistant(
                since = System.currentTimeMillis() - SEMANTIC_WINDOW_MS,
                model = modelId,
                limit = SEMANTIC_SCAN_LIMIT,
                assistantId = assistantId,
            )
        } else {
            messageEmbeddingDao.since(
                since = System.currentTimeMillis() - SEMANTIC_WINDOW_MS,
                model = modelId,
                limit = SEMANTIC_SCAN_LIMIT,
            )
        }
        if (candidates.isEmpty()) return emptyList()
        // The newest-first scan cap can hide older in-window messages; say so
        // instead of silently returning a truncated candidate pool.
        if (candidates.size >= SEMANTIC_SCAN_LIMIT) {
            runCatching {
                Log.w(TAG, "semantic scan hit the $SEMANTIC_SCAN_LIMIT-row cap; older in-window messages were not scanned")
            }
        }
        // Full-protocol follow-up (L8-06b): a blob whose length drifted from the query
        // vector (old model file, truncated row) silently scored 0.0 and vanished.
        // Count them and say so once per query; scoring is unchanged.
        var dimMismatches = 0
        // decode+cosine runs on Dispatchers.Default with a per-row
        // cancellation check: ~4,000 blobs (~24 MB) used to decode on the caller's
        // dispatcher (Main for the search screen and the conversation_search tool), and the
        // tight loop could not be interrupted when a newer search superseded it.
        val rankedIds = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            candidates
                .mapNotNull { row ->
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val vector = decodeFloats(row.vector)
                    if (vector.size != queryVector.size) {
                        dimMismatches++
                        null
                    } else {
                        row.messageId to cosineSimilarity(vector, queryVector)
                    }
                }
                .filter { it.second >= SEMANTIC_MIN_SCORE }
                .sortedByDescending { it.second }
                .take(limit)
                .map { it.first }
        }
        if (dimMismatches > 0) {
            Log.w(TAG, "searchSemantic: $dimMismatches rows had a vector length != ${queryVector.size}; skipped")
        }
        if (rankedIds.isEmpty()) return emptyList()
        val rows = messageFtsManager.rowsForMessageIds(rankedIds, assistantId)
        val byId = rows.associateBy { it.messageId }
        return rankedIds.mapNotNull { byId[it] }
    }

    private suspend fun embedNewRows(rows: List<MessageEmbedRow>): Int {
        if (rows.isEmpty()) return 0
        ensureHashesSeeded()
        // Resolve the target FIRST: the skip key is model-aware now.
        val target = resolveTarget() ?: return 0
        // Stop hashing the WHOLE conversation per save: fill one batch and
        // stop, instead of hashing every row before the take().
        val missing = ArrayList<MessageEmbedRow>(EMBED_BATCH)
        // Newest first (same rationale as the boot backfill).
        for (row in rows.asReversed()) {
            if (missing.size >= EMBED_BATCH) break
            if (knownHashes[row.messageId] != modelHashKey(target.first.modelId, sha256Hex(row.text))) missing += row
        }
        if (missing.isEmpty()) return 0
        return embedBatch(missing, target)
    }

    private suspend fun embedBatch(
        rows: List<MessageEmbedRow>,
        target: Pair<me.rerere.ai.provider.Model, me.rerere.ai.provider.ProviderSetting>,
    ): Int = mutex.withLock {
        val result = runCatching {
            withTimeoutOrNull(EMBED_TIMEOUT_MS) {
                providerManager.getProviderByType(target.second)
                    .generateEmbedding(
                        target.second,
                        EmbeddingGenerationParams(model = target.first, input = rows.map { it.text }),
                    )
            }
        }.getOrElse { e ->
            Log.w(TAG, "embedding call failed", e)
            return@withLock 0
        } ?: return@withLock 0
        // Full-protocol round - size mismatch means the batch would be misaligned; drop it.
        if (result.embeddings.size != rows.size) {
            Log.w(TAG, "embedding batch size mismatch: ${result.embeddings.size} != ${rows.size}; batch dropped")
            return@withLock 0
        }
        val now = System.currentTimeMillis()
        var stored = 0
        rows.forEachIndexed { index, row ->
            val vector = result.embeddings.getOrNull(index)?.toFloatArray() ?: return@forEachIndexed
            val hash = sha256Hex(row.text)
            messageEmbeddingDao.upsertAll(
                listOf(
                    MessageEmbeddingEntity(
                        messageId = row.messageId,
                        conversationId = row.conversationId,
                        model = target.first.modelId,
                        textHash = hash,
                        vector = encodeFloats(vector),
                        updatedAt = now,
                        messageAt = row.messageAt,
                        // Mirror the serving window value exactly:
                        // the message's time when known, else the refresh stamp.
                        effectiveAt = row.messageAt ?: now,
                    )
                )
            )
            knownHashes[row.messageId] = modelHashKey(target.first.modelId, hash)
            stored++
        }
        stored
    }

    private suspend fun embedQuery(
        text: String,
        target: Pair<me.rerere.ai.provider.Model, me.rerere.ai.provider.ProviderSetting>,
    ): FloatArray? {
        val cacheKey = "${target.first.modelId}\u0000$text"
        mutex.withLock { queryCache[cacheKey]?.let { return it } }
        val vector = runCatching {
            // Every other embedding call is bounded (embedBatch = 20 s); an
            // unbounded query embed stalled semantic search for the shared HTTP read
            // timeout instead.
            withTimeoutOrNull(EMBED_TIMEOUT_MS) {
                providerManager.getProviderByType(target.second)
                    .generateEmbedding(
                        target.second,
                        EmbeddingGenerationParams(model = target.first, input = listOf(text)),
                    )
                    .embeddings.firstOrNull()?.toFloatArray()
            }
        }.getOrElse { e ->
            Log.w(TAG, "query embedding failed", e)
            null
        } ?: return null
        mutex.withLock { queryCache[cacheKey] = vector }
        return vector
    }

    private suspend fun resolveTarget(): Pair<me.rerere.ai.provider.Model, me.rerere.ai.provider.ProviderSetting>? {
        // Load-guarded read (placeholder would resolve no model).
        val settings = settingsStore.settingsFlowRaw.first()
        val model = resolveEmbeddingModel(settings) ?: return null
        val provider = model.findProvider(settings.providers) ?: return null
        return model to provider
    }
}

/** Message ids whose embeddings stay when [conversation] is saved, versions not shown included. */
internal fun embeddingKeepIds(conversation: Conversation): List<String> =
    conversation.allNodes()
        .flatMap { it.messages }
        .map { it.id.toString() }
        .distinct()

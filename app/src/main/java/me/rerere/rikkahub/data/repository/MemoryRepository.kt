package me.rerere.rikkahub.data.repository

import android.util.Log
import androidx.room.withTransaction
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import me.rerere.rikkahub.data.ai.capUserProfile
import me.rerere.rikkahub.data.ai.forgetInProfile
import me.rerere.rikkahub.data.ai.withoutFacts
import me.rerere.rikkahub.data.ai.memory.factWords
import me.rerere.rikkahub.data.ai.memory.forgottenFacts
import me.rerere.rikkahub.data.ai.memory.holdsWord
import me.rerere.rikkahub.data.ai.memory.EmbeddingGateway
import me.rerere.rikkahub.data.ai.memory.MemoryEmbeddingService
import me.rerere.rikkahub.data.ai.memory.cosineSimilarity
import me.rerere.rikkahub.data.ai.memory.RecallArm
import me.rerere.rikkahub.data.ai.memory.RecallSignal
import me.rerere.rikkahub.data.ai.memory.RecallSignalCache
import me.rerere.rikkahub.data.ai.memory.STAND_IN_DETAIL
import me.rerere.rikkahub.data.ai.memory.rankRecallSignal
import me.rerere.rikkahub.data.ai.memory.ScoreBucket
import me.rerere.rikkahub.data.ai.memory.decodeFloats
import me.rerere.rikkahub.data.ai.memory.ARCHIVED_TAG
import me.rerere.rikkahub.data.ai.memory.KIND_TAG_PREFIX
import me.rerere.rikkahub.data.ai.memory.ARCHIVE_EXEMPT_KINDS
import me.rerere.rikkahub.data.ai.memory.isArchivedMemory
import me.rerere.rikkahub.data.ai.memory.isInsightMemory
import me.rerere.rikkahub.data.ai.memory.INSIGHT_TAG
import me.rerere.rikkahub.data.ai.memory.NO_INSIGHT_ENTITY_TYPE
import me.rerere.rikkahub.data.ai.memory.foldForMatch
import me.rerere.rikkahub.data.ai.memory.MemoryAnchors
import me.rerere.rikkahub.data.ai.memory.anchorsConflict
import me.rerere.rikkahub.data.ai.memory.anchorsCover
import me.rerere.rikkahub.data.ai.memory.memoryAnchorsOf
import me.rerere.rikkahub.data.ai.memory.memoryKindOf
import me.rerere.rikkahub.data.ai.memory.queryIntentKinds
import me.rerere.rikkahub.data.ai.memory.queryTimeWindow
import me.rerere.rikkahub.data.ai.memory.shouldArchiveMemory
import me.rerere.rikkahub.data.ai.memory.belief.BeliefBackfill
import me.rerere.rikkahub.data.ai.memory.belief.BeliefDefaults
import me.rerere.rikkahub.data.ai.memory.belief.BeliefLedger
import me.rerere.rikkahub.data.ai.memory.belief.BeliefSource
import me.rerere.rikkahub.data.ai.memory.belief.EvidenceChannel
import me.rerere.rikkahub.data.ai.memory.belief.EvidenceInput
import me.rerere.rikkahub.data.ai.memory.belief.EvidenceKeys
import me.rerere.rikkahub.data.ai.memory.belief.EvidenceWeights
import me.rerere.rikkahub.data.ai.memory.belief.Provenance
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.entity.MEMORY_REVISION_REASONS
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntityLinkEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntityRow
import me.rerere.rikkahub.data.db.entity.MemoryRevisionEntity
import me.rerere.rikkahub.data.model.AssistantMemory

private const val TAG = "MemoryRepository"

/**
 * Outcome of [MemoryRepository.consolidateDuplicates] so callers can explain WHY nothing
 * merged: no embedding model configured vs nothing similar enough found.
 */
/** A likely duplicate: [remove] says what [keep] (the newer one) already says. */
data class DuplicateSuggestion(val remove: AssistantMemory, val keep: AssistantMemory)

sealed interface MemoryConsolidationOutcome {
    /** [count] near-duplicates were merged into their richest copy. */
    data class Merged(val count: Int) : MemoryConsolidationOutcome

    /** Embeddings are available but there was nothing (or not enough) to compare. */
    data object NoCandidates : MemoryConsolidationOutcome

    /** No embedding service/model is configured - merging needs one. */
    data object Unavailable : MemoryConsolidationOutcome
}

/**
 * Cosine alone merged DISTINCT facts ("wife's birthday is March 3" vs
 * "daughter's birthday is March 3" score high on the same embedding) and deleted the loser.
 * A merge must also share subject matter: Jaccard overlap of content tokens, with common
 * function words and the verb "prefers" removed (it is a house style, not a subject).
 *
 * Conservative by design: a true paraphrase with different words will not merge here. The
 * cost of keeping two near-duplicates is a slightly noisier recall; the cost of merging two
 * distinct facts is silent data loss.
 */
/**
 * Scopes a bulk wipe must clear: the pool itself and the reserved
 * "About the user" profile row that is stored beside it (profile:<scope>).
 */
internal fun memoryWipeScopes(assistantId: String): List<String> =
    listOf(assistantId, MemoryRepository.profileScopeOf(assistantId))

internal fun memoryContentsShareSubject(a: String, b: String): Boolean {
    val left = memorySubjectTokens(a)
    val right = memorySubjectTokens(b)
    if (left.isEmpty() || right.isEmpty()) return false
    val onlyLeft = left - right
    val onlyRight = right - left
    // One side is a strict extension of the other ("loves coffee" / "loves coffee and
    // drinks it every morning"): same subject, more detail. Merge - unless the extra words name
    // another person ("lives in Lisbon" / "sister lives in Lisbon"): that is a different subject
    // wearing the same sentence, and merging it deleted the owner's own fact.
    if (onlyLeft.isEmpty() || onlyRight.isEmpty()) {
        return (onlyLeft + onlyRight).none { it in MEMORY_OTHER_PERSON_WORDS }
    }
    // A one-for-one substitution is a different subject wearing the same template:
    // wife/daughter, brother/sister, dark/light. Never merge on similarity alone.
    if (onlyLeft.size == 1 && onlyRight.size == 1) return false
    val intersection = left.count { it in right }
    val union = left.size + right.size - intersection
    return union > 0 && intersection.toDouble() / union >= MEMORY_MERGE_TOKEN_OVERLAP
}

internal fun memorySubjectTokens(text: String): Set<String> =
    text.lowercase()
        .split(Regex("[^\\p{L}\\p{N}]+"))
        .filter { it.length >= 3 && it !in MEMORY_SUBJECT_STOPWORDS }
        .toSet()

internal const val MEMORY_MERGE_TOKEN_OVERLAP = 0.6

/**
 * The words a paraphrase merge target must share with the new text: its content words without
 * the house style ("user", "prefers"), which nearly every row shares.
 */
private fun mergeCandidateWords(text: String): Set<String> = memoryTokens(text) - MEMORY_SUBJECT_STOPWORDS

/**
 * Words that introduce someone other than the owner. A fact that differs from another only by
 * one of these is about a different person. English, Russian and Azerbaijani (the app's
 * languages), lower case, 3+ letters (shorter tokens never reach [memoryContentsShareSubject]).
 */
internal val MEMORY_OTHER_PERSON_WORDS = setOf(
    // English
    "sister", "brother", "sibling", "mother", "mom", "mum", "father", "dad", "parent", "parents",
    "wife", "husband", "spouse", "partner", "girlfriend", "boyfriend", "fiance", "fiancee",
    "son", "daughter", "child", "children", "kid", "kids", "baby", "grandma", "grandmother",
    "grandpa", "grandfather", "grandson", "granddaughter", "uncle", "aunt", "cousin", "nephew",
    "niece", "friend", "friends", "colleague", "coworker", "boss", "manager", "neighbor",
    "neighbour", "roommate", "teacher", "doctor", "client", "employee", "family",
    // Russian
    "сестра", "брат", "мать", "мама", "отец", "папа", "жена", "муж", "сын", "дочь", "ребенок",
    "ребёнок", "дети", "бабушка", "дедушка", "дядя", "тётя", "тетя", "друг", "подруга",
    "коллега", "начальник", "сосед", "соседка",
    // Azerbaijani
    "bacı", "bacısı", "qardaş", "qardaşı", "ana", "anası", "ata", "atası", "həyat", "yoldaşı",
    "oğul", "oğlu", "qız", "qızı", "uşaq", "uşağı", "nənə", "nənəsi", "baba", "babası", "əmi",
    "dayı", "xala", "bibi", "dost", "dostu", "rəfiqə", "rəfiqəsi", "həmkar", "həmkarı", "müdir",
    "qonşu", "ailə",
)

internal val MEMORY_SUBJECT_STOPWORDS = setOf(
    "the", "and", "but", "for", "with", "that", "this", "from", "into", "user",
    "prefers", "prefer", "likes", "like", "wants", "want", "uses", "use",
)

/**
 * The merged text of a paraphrase merge.
 *
 * Bounded by [MAX_MEMORY_CONTENT_CHARS] (the same cap `updateContent` applies), never by twice the
 * extraction budget: a stored memory may legitimately hold 2,000 characters, so an 800-character
 * take silently deleted most of it the first time a short paraphrase arrived. A cut at the cap
 * happens at a word boundary, because a fact that ends mid-word reads as corruption.
 */
internal fun mergeWithinCap(
    stored: String,
    addition: String,
    cap: Int = me.rerere.rikkahub.data.repository.MemoryRepository.Companion.MAX_MEMORY_CONTENT_CHARS,
): String {
    val joined = (stored + " " + addition.trim()).trim()
    if (joined.length <= cap) return joined
    val cut = joined.take(cap)
    val boundary = cut.lastIndexOf(' ')
    return (if (boundary > cap * 3 / 4) cut.take(boundary) else cut).trimEnd()
}

class MemoryRepository(
    private val memoryDAO: MemoryDAO,
    private val embeddingService: EmbeddingGateway? = null,
    // Multi-table mutations (addMemory's duplicate-check+insert,
    // resolveConflict's content/tags/links/delete/revisions) run in one Room transaction.
    // Nullable so fake-DAO unit tests stay construction-compatible; production DI always
    // passes the real database.
    private val database: AppDatabase? = null,
) {

    /** Runs [block] atomically when the real database is wired in; plain [block] for fakes. */
    private suspend fun <T> inWriteTransaction(block: suspend () -> T): T =
        if (database != null) database.withTransaction { block() } else block()
    companion object {
        const val GLOBAL_MEMORY_ID = "__global__"

        /** Pinned rows read for a turn that skips recall. */
        const val PINNED_PROMPT_LIMIT = 20

        /** How long "Recently deleted" keeps a memory before the bin empties it. */
        const val TRASH_KEEP_MS = 30L * 24 * 60 * 60 * 1000

        /** Reserved scope prefix for the synthesized profile row. */
        internal const val PROFILE_SCOPE_PREFIX = "profile:"

        /** The profile scope for a memory scope (same assistant scoping). */
        fun profileScopeOf(memoryScope: String): String = PROFILE_SCOPE_PREFIX + memoryScope

        /** Semantic recall pre-selects this many rows; the prompt builder still caps. */
        const val SEMANTIC_RECALL_LIMIT = 40

        /** Serving cap on the non-pinned half of a recall scan. */
        internal const val RECALL_SCAN_CAP = 2_000

        /** Ids per vector read, under SQLite's bound-variable limit. */
        private const val VECTOR_READ_CHUNK = 500

        /**
         * An archived memory comes back into a turn only on a match this strong by meaning (or on
         * a name the message says); weaker ones stay in the archive.
         */
        const val ARCHIVED_RECALL_MIN_SIMILARITY = 0.5

        /** Archived memories one turn may bring back. */
        const val ARCHIVED_RECALL_EXTRAS = 2

        /** Rows wiped this close to an assistant pool's newest wipe went with the assistant. */
        private const val ASSISTANT_WIPE_SPAN_MS = 10L * 60 * 1000

        /**
         * Per-memory write cap shared by the repository, the memory tool
         * schema and the memory UI counter. A single unbounded row could otherwise blow the
         * prompt-builder budget for every turn.
         */
        const val MAX_MEMORY_CONTENT_CHARS = 2_000

        /**
         * [content] within the write cap for a row in [scope]. The profile row has its own, larger
         * cap and is never cut mid-sentence ([capUserProfile]); every other row is cut at
         * [MAX_MEMORY_CONTENT_CHARS].
         */
        private fun cappedContentFor(scope: String?, content: String): String =
            if (scope?.startsWith(PROFILE_SCOPE_PREFIX) == true) capUserProfile(content) else content.take(MAX_MEMORY_CONTENT_CHARS)

        /**
         * Cap on semantic search rows; the UI surfaces it when hit instead
         * of silently hiding the remainder.
         */
        const val SEMANTIC_SEARCH_LIMIT = 500

        /** Minimum score for SEARCH consumers (tool + UI). Recall keeps the
         *  documented no-floor recency blend; its message-search twin enforces 0.30 too. */
        const val SEARCH_MIN_SIMILARITY = 0.30

        /**
         * Absolute relevance floor for prompt-injection recall: cosine
         * matches weaker than this are noise ("user" rows scoring 0.1-0.2 on every turn)
         * and are dropped instead of injected AND stamped. Lexical/entity hits and the
         * secondary-message arm qualify on their own strength; a fully signal-less pool
         * still hands over to the recency fallback (unchanged contract).
         */
        const val RECALL_MIN_SIMILARITY = 0.33

        /**
         * Recall runs before the reply starts. A slow embedding provider (or one busy with a
         * backfill) gets this long to embed the turn's text; past it, keyword recall serves the
         * turn instead of the reply waiting up to the 20 s call timeout.
         */
        const val RECALL_EMBED_BUDGET_MS = 3_000L

        /**
         * How many entity-graph matches may top up the fused recall set
         * beyond its ranked top-N per turn (the prompt-level cap still trims the final list).
         */
        const val GRAPH_RECALL_EXTRAS = 5

        /** Update candidates an extraction gets for the people and things its message names. */
        const val ENTITY_OFFER_EXTRAS = 4

        /** D3: the best matches whose entities are followed, what one hop may add, and the most
         *  memories an entity may be linked to before it stops saying anything. */
        const val SECOND_HOP_SEEDS = 3
        const val SECOND_HOP_EXTRAS = 3
        const val SECOND_HOP_MAX_DEGREE = 20

        /** Phase 4 - rows a named time ("last week") adds beyond the fused top-N. */
        const val TIME_RECALL_EXTRAS = 3

        /** Phase 7a (M4) - cap for the model-facing `memory_search` tool. */
        const val SEARCH_TOOL_LIMIT_MAX = 20

        /** Phase 7b (M1) - cosine at/above which a new extracted item merges into an existing memory. */
        const val MERGE_SIMILARITY_THRESHOLD = 0.93

        /** Memory SOTA program - recall surfaces "previous" lines only for supersessions
         *  within this window (recent transitions teach; old ones would only clutter). */
        // Widened 30d -> 90d: a "previous" line still teaches within a
        // quarter; inside 30d it was dropped just as the user might need the contrast.
        const val RECENT_SUPERSESSION_WINDOW_MS = 90L * 24 * 60 * 60 * 1000

        /** Memory SOTA program - suspected-conflict band floor.
         *  Pairs ABOVE the merge threshold are NOT excluded any more - the merge also
         *  requires a shared subject, so a near-identical contradiction is refused there and
         *  must be reported here. */
        const val CONFLICT_SIMILARITY_MIN = 0.75

        /** ...and the pair must share this fraction of the smaller side's content tokens. */
        const val CONFLICT_TOKEN_OVERLAP_MIN = 0.30

        /** Cap on reported suspect pairs per scan. */
        const val CONFLICT_PAIR_LIMIT = 10

        /**
         * The no-signal recency fallback is capped: "thanks!"-style turns used
         * to inject up to the full recall limit of irrelevant rows every time.
         */
        const val NO_SIGNAL_FALLBACK_LIMIT = 8

        /**
         * Merge thresholds are embedding-space dependent: cosine distributions
         * differ per model family, so one global 0.93 served nobody well. Per-prefix
         * defaults; an unknown model keeps the historical constant. (Auto-calibration from
         * the store's own similarity histogram is a later slice.)
         */
        /**
         * The recall floor for [modelId]'s similarity scale: [RECALL_MIN_SIMILARITY] moved by the
         * same offset that model's merge threshold has from the default (models that score
         * paraphrases lower score related facts lower too).
         */
        fun recallFloorFor(modelId: String?): Double =
            RECALL_MIN_SIMILARITY + (mergeThresholdFor(modelId) - MERGE_SIMILARITY_THRESHOLD)

        fun mergeThresholdFor(modelId: String?): Double {
            val m = modelId?.lowercase().orEmpty()
            return when {
                m.contains("nomic") -> 0.90
                m.contains("minilm") || m.contains("all-mini") -> 0.88
                m.contains("mxbai") -> 0.92
                m.contains("snowflake") -> 0.93
                else -> MERGE_SIMILARITY_THRESHOLD
            }
        }

        /** Memory SOTA program (v41) - caps for the entity/tag layer. */
        const val MAX_MEMORY_TAGS = 5
        /** The app's own marks may run longer than an owner's tag (a slot name). */
        const val SYSTEM_TAG_MAX_CHARS = 64
        const val MAX_MEMORY_ENTITIES = 3
    }

    /**
     * findDuplicate + insert is check-then-act: post-turn extraction for
     * two conversations (or an extraction racing the memory tool) could insert the same row
     * twice. Serialize writes per repository instance; a unique index over a normalized
     * content column would be the alternative but needs a schema migration.
     *
     * Lock order: this mutex first, then any database transaction ([inWriteTransaction]),
     * never the reverse. A transaction holds the database's write connection; taking it before
     * the mutex while another writer held the mutex and waited for the connection froze every
     * memory write (2026-11-06 review, D1).
     */
    private val writeMutex = Mutex()

    /**
     * Memory plan 1.4 - how sure Axon is of each memory and the evidence behind it. Null without
     * the real database (fake-DAO tests), where belief writes are skipped.
     */
    val beliefs: BeliefLedger? by lazy { database?.beliefDao()?.let { BeliefLedger(it) } }

    /**
     * Memory plan 3.4 - his ideas: status, origin, re-invention links and revival hits (memory_idea).
     * Null without the real database (fake-DAO tests), where idea writes are skipped.
     */
    val ideas: me.rerere.rikkahub.data.ai.memory.ideas.IdeaMemory? by lazy {
        database?.let { db ->
            me.rerere.rikkahub.data.ai.memory.ideas.IdeaMemory(
                beliefDao = db.beliefDao(),
                memoryRepository = this,
                chatOf = me.rerere.rikkahub.data.ai.memory.ideas.IdeaMemory.chatLookup(db.conversationDao()),
            )
        }
    }

    /**
     * A belief write next to a memory write. It never fails the memory write: a failure is
     * logged and the memory stands. Runs outside any database transaction.
     */
    private suspend fun beliefWrite(what: String, block: suspend (BeliefLedger) -> Unit) {
        val ledger = beliefs ?: return
        try {
            block(ledger)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "belief write failed ($what)", e)
        }
    }

    /** [provenance], or "said" when none was given, carrying [sourceConversationId] when it has none. */
    private fun provenanceOf(provenance: Provenance?, sourceConversationId: String?): Provenance {
        val base = provenance ?: Provenance(BeliefSource.SAID)
        return if (base.conversationId == null && sourceConversationId != null) base.copy(conversationId = sourceConversationId) else base
    }

    /**
     * He said [memory] again (an extraction merged into it). One support per chat: the chat it was
     * first said in, or already counted, adds nothing. Only his own plain words count: a journal
     * or insight writer never confirms a belief, and neither does a "maybe" said again.
     */
    private suspend fun saidAgain(memory: AssistantMemory, provenance: Provenance?, sourceConversationId: String?) {
        val effective = provenanceOf(provenance, sourceConversationId)
        val conversationId = effective.conversationId?.takeIf { it.isNotBlank() } ?: return
        if (effective.source != BeliefSource.SAID && !effective.toolSaid) return
        if (!effective.hedge.isNullOrBlank()) return
        beliefWrite("said again #${memory.id}") { ledger ->
            // A row from before beliefs existed starts from its own defaults, not a bare "said".
            ledger.seedDefault(BeliefDefaults.of(memory.id, memory.tags, memory.pinned, memory.reviewedAt, memory.content))
            ledger.addEvidence(
                memory.id,
                EvidenceInput(
                    polarity = 1,
                    channel = EvidenceChannel.SAID,
                    independenceKey = EvidenceKeys.said(conversationId),
                    weight = EvidenceWeights.SAID_AGAIN,
                    conversationId = conversationId,
                ),
            )
        }
    }

    /**
     * Dispatcher for the CPU-heavy memory computations (embedding blob
     * decode + cosine ranking/consolidation). Default runs them off the caller thread
     * (per-turn recall was ranking on Main; consolidation is O(n^2) over every row).
     * Tests substitute a recording dispatcher to pin the switch.
     */
    internal var computeDispatcher: CoroutineDispatcher = Dispatchers.Default

    private fun MemoryEntity.toAssistantMemory() = AssistantMemory(
        id = id,
        content = content,
        createdAt = createdAt,
        updatedAt = updatedAt,
        sourceConversationId = sourceConversationId,
        lastUsedAt = lastUsedAt,
        usedCount = usedCount,
        pinned = pinned,
        reviewedAt = reviewedAt,
        tags = tags,
    )

    fun getMemoriesOfAssistantFlow(assistantId: String): Flow<List<AssistantMemory>> =
        memoryDAO.getMemoriesOfAssistantFlow(assistantId)
            .map { entities -> entities.map { it.toAssistantMemory() } }

    /**
     * The synthesized "About the user" profile for a memory scope, stored
     * under a reserved scope so recall/search/list (which query the real scope) never see
     * it; backups carry it like any memory.
     */
    suspend fun getUserProfile(memoryScope: String): AssistantMemory? =
        withContext(Dispatchers.IO) {
            memoryDAO.getMemoriesOfAssistant(profileScopeOf(memoryScope))
                .firstOrNull()
                ?.toAssistantMemory()
        }

    /** Upsert the profile row: manual edits and the daily synthesis both
     *  land here through the normal revision-aware update path. */
    suspend fun setUserProfile(memoryScope: String, content: String, reason: String = "edit"): AssistantMemory? {
        val capped = capUserProfile(content.trim())
        val scope = profileScopeOf(memoryScope)
        val existing = withContext(Dispatchers.IO) {
            memoryDAO.getMemoriesOfAssistant(scope).firstOrNull()
        }
        // Clearing the editor DELETES the profile instead of throwing:
        // a blank save used to surface as a failed save while the old pixel stayed put.
        if (capped.isBlank()) {
            if (existing != null) deleteMemory(existing.id)
            return null
        }
        return if (existing == null) {
            addMemory(assistantId = scope, content = capped)
        } else {
            updateContent(id = existing.id, content = capped, scopeId = scope, reason = reason)
        }
    }

    /** A scope's pinned memories: they ride every prompt, a trivial turn's included. */
    suspend fun pinnedMemories(scope: String, limit: Int = PINNED_PROMPT_LIMIT): List<AssistantMemory> =
        memoryDAO.recallScan(scope, model = null, limit = limit).filter { it.pinned }.map { it.toAssistantMemory() }

    /** A pool's memories. Their vectors are never read here: a memory as the app shows it has none. */
    suspend fun getMemoriesOfAssistant(assistantId: String): List<AssistantMemory> {
        return memoryDAO.memoriesWithoutVectors(assistantId)
            .map { it.toAssistantMemory() }
    }

    fun getGlobalMemoriesFlow(): Flow<List<AssistantMemory>> =
        memoryDAO.getMemoriesOfAssistantFlow(GLOBAL_MEMORY_ID)
            .map { entities -> entities.map { it.toAssistantMemory() } }

    suspend fun getGlobalMemories(): List<AssistantMemory> = getMemoriesOfAssistant(GLOBAL_MEMORY_ID)

    /**
     * SOTA round - resolves the ids a turn's recall annotation carries to live rows (the
     * in-chat recall sheet). Rows deleted after the turn simply resolve to nothing.
     */
    suspend fun getByIds(ids: List<Int>): List<AssistantMemory> {
        if (ids.isEmpty()) return emptyList()
        return memoryDAO.getByIds(ids).map { it.toAssistantMemory() }
    }

    suspend fun deleteMemoriesOfAssistant(assistantId: String) {
        // The wipe owns the write lock and also removes the reserved
        // profile row. The profile lives under `profile:<scope>`, so the old per-scope query
        // left it behind and every turn kept injecting facts the user had just deleted; the
        // daily refresher refuses to rebuild below its memory floor, so the stale profile
        // was permanent.
        val wiped = mutableListOf<Int>()
        writeMutex.withLock {
            val now = System.currentTimeMillis()
            for (scope in memoryWipeScopes(assistantId)) {
                val rows = memoryDAO.getMemoriesOfAssistant(scope)
                rows.forEach { row ->
                    runCatching { memoryDAO.deleteMemoryWithRevision(row.id, now, me.rerere.rikkahub.data.db.entity.MemoryTrashReason.WIPED) }
                        .onFailure { Log.w(TAG, "bulk memory wipe: revision for #${row.id} failed", it) }
                        .onSuccess { deleted -> if (deleted) wiped += row.id }
                }
            }
        }
        // A wiped idea's weekly research watch stops now, not when the bin empties in 30 days.
        wiped.forEach { ideas?.stopWatching(it) }
    }

    /**
     * [scopeId] pins the record to the calling pool: ids are small
     * sequential integers, so a prompt-injected tool call could otherwise edit another
     * assistant's (or the global) rows by guessing. Null keeps the unscoped UI path.
     * Blank content is rejected and the old vector is dropped in the same
     * statement, so an edit that never re-embeds stays repairable by the backfill.
     * Content is capped at [MAX_MEMORY_CONTENT_CHARS].
     * [provenance] (memory plan 1.4): his own edit (OWNER) re-anchors the belief; any other
     * source only makes one for a row that has none.
     */
    suspend fun updateContent(
        id: Int,
        content: String,
        scopeId: String? = null,
        reason: String = "edit",
        provenance: Provenance? = null,
    ): AssistantMemory {
        // The read-modify-write is serialized with addMemory:
        // racing extractions could interleave an update with a merge/insert (the write lock
        // used to cover only addMemory/restoreDeleted).
        return writeMutex.withLock {
            val updated = updateContentLocked(id, content, scopeId, reason)
            if (provenance != null) beliefWrite("edit #$id") { it.recordNew(id, provenance) }
            updated
        }
    }

    /**
     * [updateContent] only while the row still says [expected]. A merge is prepared from a read
     * taken before the write lock (and an embedding call); an edit the owner saved meanwhile
     * used to be overwritten by the merged text. Null when the row changed or is gone.
     */
    private suspend fun updateContentIfUnchanged(
        id: Int,
        expected: String,
        content: String,
        scopeId: String,
        reason: String,
    ): AssistantMemory? = writeMutex.withLock {
        // Changed or gone: the caller writes the new fact as its own row instead.
        if (memoryDAO.getMemoryById(id)?.content != expected) null else updateContentLocked(id, content, scopeId, reason)
    }

    /** [updateContent] without taking the lock; callers must hold [writeMutex]. */
    private suspend fun updateContentLocked(
        id: Int,
        content: String,
        scopeId: String?,
        reason: String,
    ): AssistantMemory {
        require(content.isNotBlank()) { "Memory content must not be blank" }
        val capped = cappedContentFor(scopeId, content)
        val old = memoryDAO.getMemoryById(id) ?: error("Memory record #$id not found")
        if (scopeId != null) {
            require(old.assistantId == scopeId) { "Memory record #$id is outside this scope" }
        }
        val now = System.currentTimeMillis()
        // Memory SOTA program - the replaced text becomes a revision in the same transaction
        // (the same UPDATE keeps the vector clear; the fire-and-forget
        // enqueue below may fail, and an edit must never keep ranking by its old text).
        // Unknown reasons coerce to "edit" so the trail stays queryable.
        val validReason = reason.takeIf { it in MEMORY_REVISION_REASONS } ?: "edit"
        val revisionId = memoryDAO.updateContentWithRevision(id, capped, now, validReason)
        if (revisionId != null) {
            kotlinx.coroutines.currentCoroutineContext()[RevisionRecorder]?.firstByMemory?.putIfAbsent(id, revisionId)
        }
        embeddingService?.enqueue(id, capped)
        return old.copy(content = capped, updatedAt = now).toAssistantMemory()
    }

    /**
     * Phase 9.5 - normalized form used for duplicate detection: trimmed, lowercased,
     * whitespace-collapsed. Punctuation stays significant, so a reworded near-duplicate
     * still inserts.
     */
    internal fun normalizeMemoryContent(content: String): String =
        content.trim().lowercase().replace(Regex("\\s+"), " ")

    /** Phase 9.5 - the assistant's record whose normalized content equals this content's. */
    suspend fun findDuplicate(assistantId: String, content: String): AssistantMemory? {
        val needle = normalizeMemoryContent(content)
        if (needle.isEmpty()) return null
        // Ids and text only: this runs inside the write transaction, and loading every row's
        // embedding blob there held the lock for the whole pool's vectors.
        val hit = memoryDAO.contentsOfAssistant(assistantId)
            .firstOrNull { normalizeMemoryContent(it.content) == needle } ?: return null
        return memoryDAO.getMemoryById(hit.id)?.toAssistantMemory()
    }

    /**
     * Insert a memory. Phase 9.5 - a normalized duplicate is rejected by returning the
     * EXISTING record instead of inserting a second row (the caller sees the same id it
     * would have gotten from an edit). Phase 9.1 - stamps created/updated timestamps and
     * the optional source conversation id. Memory plan 1.4 - a new row gets its belief from
     * [provenance] ("said" in [sourceConversationId] when null); the profile row gets none.
     */
    suspend fun addMemory(
        assistantId: String,
        content: String,
        sourceConversationId: String? = null,
        provenance: Provenance? = null,
    ): AssistantMemory = addMemoryTracked(assistantId, content, sourceConversationId, provenance).first

    /** [addMemory], also saying whether a row was inserted (false: an exact duplicate was returned). */
    private suspend fun addMemoryTracked(
        assistantId: String,
        content: String,
        sourceConversationId: String?,
        provenance: Provenance?,
    ): Pair<AssistantMemory, Boolean> {
        require(content.isNotBlank()) { "Memory content must not be blank" }
        // Same write cap the tool schema and the UI counter enforce (the profile row has its own).
        val capped = cappedContentFor(assistantId, content)
        // The duplicate re-check lives INSIDE the lock so two racing
        // writers cannot both pass it; the loser returns the winner's row.
        // Lock first, then the transaction (see [writeMutex]).
        return writeMutex.withLock {
            val result = inWriteTransaction {
                findDuplicate(assistantId, capped)?.let { return@inWriteTransaction it to false }
                val now = System.currentTimeMillis()
                val id = memoryDAO.insertMemory(
                    MemoryEntity(
                        assistantId = assistantId,
                        content = capped,
                        createdAt = now,
                        updatedAt = now,
                        sourceConversationId = sourceConversationId,
                    )
                ).toInt()
                // Wire-up round - embed in the background; recall still works without it.
                embeddingService?.enqueue(id, capped)
                AssistantMemory(
                    id = id,
                    content = capped,
                    createdAt = now,
                    updatedAt = now,
                    sourceConversationId = sourceConversationId,
                ) to true
            }
            // After the commit, still under the lock: the row stands even if this write fails.
            val (row, inserted) = result
            if (inserted && !assistantId.startsWith(PROFILE_SCOPE_PREFIX)) {
                beliefWrite("new #${row.id}") { it.recordNew(row.id, provenanceOf(provenance, sourceConversationId)) }
            }
            result
        }
    }

    /**
     * Wire-up round - semantic recall for prompt injection: rank this scope's memories
     * against the user's current message. Falls back to the recency path whenever the
     * embedding path is unavailable (no model, no embedded rows, embed failure) so a
     * turn never depends on it.
     */
    suspend fun getMemoriesForInjectionSemantic(
        assistantId: String,
        query: String,
        limit: Int = SEMANTIC_RECALL_LIMIT,
        /** Previous user message; fused as a second RRF arm when present. */
        secondaryQuery: String? = null,
        /** Scopes the recall-signal cache to the calling conversation. */
        conversationKey: String? = null,
    ): List<AssistantMemory> {
        // Bound the scan in SQL. `SELECT *` with no LIMIT read every row
        // (embedding BLOB included) and then threw most of them away here; the serving cap is a
        // query parameter now, so the read is bounded by construction.
        // Vectors of the current model only: one of another model is never ranked, so it is not read.
        val currentModelId = embeddingService?.currentModelId()
        val all = run {
            val rows = memoryDAO.recallScan(assistantId, model = currentModelId, limit = RECALL_SCAN_CAP + 1)
            if (rows.size <= RECALL_SCAN_CAP) {
                rows
            } else {
                // The +1 probe means "there is more": report it without a second count query
                // unless the caller actually needs the total.
                Log.w(TAG, "recall scope exceeds the serving cap; serving pinned + newest $RECALL_SCAN_CAP")
                rows.take(RECALL_SCAN_CAP)
            }
        }
        // Linked-entity names join the lexical words (one query per recall).
        val entityNames = runCatching { memoryDAO.entityNamesByMemory(assistantId) }
            .getOrDefault(emptyList())
            .groupBy({ it.memoryId }, { it.entityName })
        // Memory round (v36) - pinned rows lead unconditionally: a pinned fact must survive
        // every ranking (the prompt-level selectMemories still enforces the hard caps).
        val pinned = all.filter { it.pinned }
        // Phase 4 - archived rows stay searchable but are no longer injected.
        val rest = all.filterNot { it.pinned || isArchivedMemory(it.tags) }
        // PERF-01 - lexical ranking and the recency sort are CPU work over the whole
        // scope; this could run on Main when recall is injected from a turn. Mirror the
        // semantic arm's computeDispatcher hop.
        // Per-row recall signals ride along: which arm carried each served
        // row; the loop persists them on the turn's annotation and the debug log prints them.
        val floor = recallFloorFor(currentModelId)
        // True once the query was embedded in time (its vector is cached for the archive check).
        var rankedByMeaning = false
        val (selected, servedSignals) = withContext(computeDispatcher) {
            val ranked = rankForQueryRanked(
                rest, query, limit,
                // Weak semantic matches stop being injected and stamped.
                minSimilarity = floor,
                secondaryQuery = secondaryQuery,
                entityNamesByMemoryId = entityNames,
                embedBudgetMs = RECALL_EMBED_BUDGET_MS,
            )
            if (ranked != null) {
                rankedByMeaning = true
                // Serve only rows with a real arm signal; no-signal filler
                // rows used to be stamped by the turn and inflated usage into a
                // self-reinforcing loop. An empty result hands over to the recency path.
                val served = ranked.filter {
                    it.similarity > 0.0 || it.lexicalHits > 0 || it.secondarySimilarity > 0.0
                }
                if (served.isNotEmpty()) {
                    val signals = served.associateTo(mutableMapOf<Int, RecallSignal>()) { row ->
                        row.entity.id to rankRecallSignal(
                            similarity = row.similarity,
                            lexicalHits = row.lexicalHits,
                            secondarySimilarity = row.secondarySimilarity,
                            entityNames = entityNames[row.entity.id].orEmpty(),
                            floor = floor,
                        )
                    }
                    served.map { it.entity } to signals
                } else {
                    // Ranked by meaning and nothing related: inject nothing. The newest rows
                    // used to fill in here, unrelated memories on every off-topic turn.
                    emptyList<MemoryEntity>() to emptyMap()
                }
            } else {
                val lexical = rankMemoryEntitiesLexical(
                    rest, query, limit, entityNamesByMemoryId = entityNames,
                )
                if (lexical.isNotEmpty()) {
                    val signals = lexical.associateTo(mutableMapOf<Int, RecallSignal>()) { entity ->
                        entity.id to RecallSignal(RecallArm.KEYWORD, ScoreBucket.WEAK)
                    }
                    lexical to signals
                } else {
                    noSignalFallback(rest, limit)
                }
            }
        }
        // Entity-graph arm: query tokens that name known entities pull the
        // memories linked to those entities (no lexical overlap needed), ordered by entity
        // degree; a small extras budget tops up the served set beyond the fused top-N.
        val graphMatches = withContext(computeDispatcher) {
            runCatching {
                val queryTokens = memoryQueryTokens(query).toSet()
                if (queryTokens.isEmpty()) {
                    emptyList()
                } else {
                    memoryDAO.entitiesOfAssistant(assistantId)
                        .filter { row -> entityNameMatchesQuery(row.name, queryTokens) }
                        .flatMap { row ->
                            val linked = memoryDAO.memoriesForEntity(row.id)
                            val degree = kotlin.math.ln(1.0 + linked.size)
                            linked.map { Triple(it.id, row.name, degree) }
                        }
                        .groupBy({ it.first }, { it.second to it.third })
                        .mapValues { (_, pairs) -> pairs.sumOf { p -> p.second } to pairs.first().first }
                        .entries.sortedByDescending { it.value.first }
                        .map { it.key to it.value.second }
                }
            }.onFailure { Log.w(TAG, "entity-graph recall arm failed", it) }
                .getOrDefault(emptyList())
        }
        val selectedIds = selected.mapTo(HashSet()) { it.id }
        // A name the message says brings its memories in, archived ones too: an archived fact
        // otherwise came back only through memory_search or his "bring back".
        val graphExtras = graphMatches
            .filterNot { it.first in selectedIds }
            .mapNotNull { (id, _) -> all.firstOrNull { it.id == id } }
            .take(GRAPH_RECALL_EXTRAS)
        // ...and so does a strong match by meaning. The query's vector is cached from the ranking
        // above, so this makes no new call; without it in time, the archive stays shut this turn.
        val archivedBack = if (!rankedByMeaning) {
            emptyList()
        } else {
            val taken = selectedIds + graphExtras.map { it.id }
            try {
                strongArchivedMatches(all.filter { !it.pinned && isArchivedMemory(it.tags) && it.id !in taken }, query)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "archived recall arm failed", e)
                emptyList()
            }
        }
        val extras = graphExtras + archivedBack
        // D3 - one hop through what the best matches are about: "my sister is Sarah" matched,
        // so "Sarah works as a nurse" comes along, though it shares no word with the question.
        val hopExtras = runCatching { secondHop(selected, servedSignals, all, selectedIds + extras.map { it.id }) }
            .onFailure { Log.w(TAG, "memory second hop failed", it) }
            .getOrDefault(emptyList())
        // Phase 4 - a question that names a time ("yesterday", "last week", "in March") also
        // pulls the rows written or changed in that window, newest first.
        val window = queryTimeWindow(query, java.time.LocalDate.now(), java.time.ZoneId.systemDefault())
        val timeExtras = if (window == null) {
            emptyList()
        } else {
            val taken = selectedIds + extras.map { it.id }
            rest.filter { row ->
                row.id !in taken && ((row.createdAt ?: -1L) in window || (row.updatedAt ?: -1L) in window)
            }.sortedByDescending { it.updatedAt ?: it.createdAt ?: 0L }
                .take(TIME_RECALL_EXTRAS)
        }
        // The served set's signals: ranked arms from the sort, PINNED for
        // pinned rows, ENTITY (+ the matched name) for graph top-ups.
        val signalMap = servedSignals.toMutableMap()
        pinned.forEach { signalMap.putIfAbsent(it.id, RecallSignal(RecallArm.PINNED)) }
        archivedBack.forEach { signalMap.putIfAbsent(it.id, RecallSignal(RecallArm.SIMILARITY, ScoreBucket.STRONG)) }
        val extraNameById = graphMatches.toMap()
        extras.forEach { entity ->
            signalMap.putIfAbsent(
                entity.id,
                RecallSignal(RecallArm.ENTITY, ScoreBucket.NONE, extraNameById[entity.id]),
            )
        }
        hopExtras.forEach { (entity, name) ->
            signalMap.putIfAbsent(entity.id, RecallSignal(RecallArm.ENTITY, ScoreBucket.NONE, name))
        }
        timeExtras.forEach { signalMap.putIfAbsent(it.id, RecallSignal(RecallArm.RECENT)) }
        if (me.rerere.common.android.Logging.isDebugLoggingEnabled()) {
            val debugLines = (pinned + selected + extras + hopExtras.map { it.first } + timeExtras).distinctBy { it.id }.map { entity ->
                val signal = signalMap[entity.id]
                "id=${entity.id} arm=${signal?.arm} bucket=${signal?.bucket} detail=${signal?.detail.orEmpty()}"
            }
            RecallSignalCache.shared.recordDebug(debugLines)
            Log.d(TAG, "recall served ${debugLines.size} rows:\n" + debugLines.joinToString("\n"))
        }
        RecallSignalCache.shared.record(conversationKey ?: RecallSignalCache.DEFAULT_KEY, signalMap, pool = assistantId)
        // No stamping here: GenerationLoop stamps exactly the rows the
        // capped prompt carries.
        return (pinned + selected + extras + hopExtras.map { it.first } + timeExtras).distinctBy { it.id }.map { it.toAssistantMemory() }
    }

    /**
     * Memories linked to the entities of the best few matches (D3), with the entity's name. A
     * name linked to very many memories (the owner's own, a home city) says nothing and is
     * skipped; stand-ins never seed a hop.
     */
    private suspend fun secondHop(
        selected: List<MemoryEntity>,
        signals: Map<Int, RecallSignal>,
        scope: List<MemoryEntity>,
        taken: Set<Int>,
    ): List<Pair<MemoryEntity, String>> {
        val seeds = selected.filter { signals[it.id]?.detail != STAND_IN_DETAIL }.take(SECOND_HOP_SEEDS)
        if (seeds.isEmpty()) return emptyList()
        val inScope = scope.associateBy { it.id }
        val found = LinkedHashMap<Int, Pair<MemoryEntity, String>>()
        for (seed in seeds) {
            for (entity in memoryDAO.entitiesForMemory(seed.id)) {
                val linked = memoryDAO.memoriesForEntity(entity.id)
                if (linked.size > SECOND_HOP_MAX_DEGREE) continue
                // M4 - a name that may be two people (colleague and cousin Kamran) is not followed.
                if (me.rerere.rikkahub.data.ai.memory.entityAmbiguous(entity.type, linked.map { it.content })) continue
                linked.forEach { row ->
                    val own = inScope[row.id]
                    if (own != null && row.id !in taken && row.id != seed.id && !isArchivedMemory(own.tags)) {
                        found.putIfAbsent(row.id, own to entity.name)
                    }
                }
            }
        }
        return found.values.take(SECOND_HOP_EXTRAS)
    }

    /**
     * Of [archived], the rows [query] matches strongly by meaning ([ARCHIVED_RECALL_MIN_SIMILARITY],
     * moved like the recall floor for the model's scale), best first, at most
     * [ARCHIVED_RECALL_EXTRAS]. Empty without a vector for the query in time.
     */
    private suspend fun strongArchivedMatches(archived: List<MemoryEntity>, query: String): List<MemoryEntity> {
        if (archived.isEmpty()) return emptyList()
        val service = embeddingService ?: return emptyList()
        val modelId = service.currentModelId() ?: return emptyList()
        val vector = kotlinx.coroutines.withTimeoutOrNull(RECALL_EMBED_BUDGET_MS) { service.embedText(query) } ?: return emptyList()
        val floor = ARCHIVED_RECALL_MIN_SIMILARITY + (mergeThresholdFor(modelId) - MERGE_SIMILARITY_THRESHOLD)
        return withContext(computeDispatcher) {
            archived.mapNotNull { row ->
                val blob = row.embedding?.takeIf { row.embeddingModel == modelId } ?: return@mapNotNull null
                val own = decodeFloats(blob).takeIf { it.size == vector.size } ?: return@mapNotNull null
                cosineSimilarity(vector, own).takeIf { it >= floor }?.let { row to it }
            }.sortedByDescending { it.second }.take(ARCHIVED_RECALL_EXTRAS).map { it.first }
        }
    }

    suspend fun getGlobalMemoriesForInjectionSemantic(
        query: String,
        limit: Int = SEMANTIC_RECALL_LIMIT,
        secondaryQuery: String? = null,
        conversationKey: String? = null,
    ): List<AssistantMemory> = getMemoriesForInjectionSemantic(GLOBAL_MEMORY_ID, query, limit, secondaryQuery, conversationKey)

    /**
     * Stamp lastUsedAt for exactly the rows that were injected. An archived row among them is
     * back in use, so it leaves the archive now rather than at the next night's decay.
     */
    suspend fun markMemoriesUsed(ids: List<Int>) {
        if (ids.isEmpty()) return
        runCatching { memoryDAO.markUsed(ids, System.currentTimeMillis()) }
        try {
            ids.distinct().chunked(VECTOR_READ_CHUNK).flatMap { memoryDAO.getByIds(it) }
                .filter { isArchivedMemory(it.tags) }
                .forEach { setArchived(it.id, false) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "used memories not taken out of the archive", e)
        }
    }

    /**
     * Wire-up round - semantic ranking for the memory UI search. Null = fall back to text
     * filter. SEARCH consumers enforce [SEARCH_MIN_SIMILARITY]: a query
     * with no real match returns empty instead of recency noise (recall carries its own,
     * lower floor - [RECALL_MIN_SIMILARITY]).
     */
    suspend fun searchMemoriesRanked(assistantId: String, query: String, limit: Int = SEMANTIC_SEARCH_LIMIT): List<AssistantMemory>? {
        val entityNames = runCatching { memoryDAO.entityNamesByMemory(assistantId) }
            .getOrDefault(emptyList())
            .groupBy({ it.memoryId }, { it.entityName })
        return rankForQuery(
            rankableRows(assistantId),
            query,
            limit,
            minSimilarity = SEARCH_MIN_SIMILARITY,
            entityNamesByMemoryId = entityNames,
        )?.map { it.toAssistantMemory() }
    }

    /**
     * [assistantId]'s rows for ranking by meaning, in one read: the vectors of the current model
     * only (one of another model was read and thrown away before), pinned and newest first up to
     * [RECALL_SCAN_CAP] like recall, none at all without a model. A row past the cap still ranks
     * by its words.
     */
    private suspend fun rankableRows(assistantId: String): List<MemoryEntity> {
        val modelId = embeddingService?.currentModelId() ?: return memoryDAO.memoriesWithoutVectors(assistantId)
        return memoryDAO.rankingRows(assistantId, modelId, RECALL_SCAN_CAP)
    }

    /**
     * Phase 7a (M4) - scoped retrieval for the model-facing `memory_search` tool: semantic
     * ranking when the embedding path is live, case-insensitive token fallback otherwise
     * (token hit-count first, DAO/recency order within equal hits). Blank query -> recent rows.
     */
    /**
     * The stored memories an extraction is offered to update: the nearest by meaning (or words),
     * plus up to [ENTITY_OFFER_EXTRAS] linked to someone or something the new text names. A
     * correction rarely repeats the old wording ("Sarah teaches now" against "my sister is a
     * nurse"), so similarity alone left the old fact live beside the new one.
     */
    suspend fun extractionCandidates(assistantId: String, probe: String, limit: Int): List<AssistantMemory> {
        val nearest = searchForTool(assistantId, probe, limit)
        val tokens = memoryQueryTokens(probe).toSet()
        if (tokens.isEmpty()) return nearest
        val taken = nearest.mapTo(HashSet()) { it.id }
        val linked = runCatching { memoriesNamedIn(assistantId, tokens) }
            .onFailure { Log.w(TAG, "extraction entity candidates failed", it) }
            .getOrDefault(emptyList())
            .filter { it.id !in taken }
            .distinctBy { it.id }
            .sortedByDescending { it.updatedAt ?: it.createdAt ?: 0L }
            .take(ENTITY_OFFER_EXTRAS)
            .map { it.toAssistantMemory() }
        return nearest + linked
    }

    /** Memories linked to an entity whose whole name is among [tokens]. */
    private suspend fun memoriesNamedIn(assistantId: String, tokens: Set<String>): List<MemoryEntity> =
        memoryDAO.entitiesOfAssistant(assistantId)
            .filter { entityNameMatchesQuery(it.name, tokens) }
            .flatMap { memoryDAO.memoriesForEntity(it.id) }

    /**
     * Plan 1.5 - the rows of [ids] that live in [assistantId], in the order given. The extraction
     * offers the rows the previous reply used; an id from another pool could never be updated
     * there (updateContent's scope check), so it is not offered.
     */
    suspend fun rowsInScope(assistantId: String, ids: List<Int>): List<AssistantMemory> {
        val wanted = ids.distinct()
        if (wanted.isEmpty()) return emptyList()
        val byId = memoryDAO.getByIds(wanted).filter { it.assistantId == assistantId }.associateBy { it.id }
        return wanted.mapNotNull { byId[it]?.toAssistantMemory() }
    }

    /**
     * Plan 1.6 - the rows of [assistantId] a recent contradiction left labile (memory_belief
     * labile_until after [nowMs]), newest first: they are offered to the extractor when the exchange
     * relates to them (relatedLabileRows), so his correction updates them instead of stacking a
     * duplicate. Empty without the real database.
     */
    suspend fun labileMemoryIds(assistantId: String, nowMs: Long): List<Int> {
        val beliefDao = database?.beliefDao() ?: return emptyList()
        val ids = beliefDao.allBeliefs().filter { (it.labileUntil ?: 0L) > nowMs }.map { it.memoryId }
        if (ids.isEmpty()) return emptyList()
        // Chunks stay under SQLite's bound-variable limit.
        return ids.chunked(500).flatMap { memoryDAO.getByIds(it) }
            .filter { it.assistantId == assistantId && !isArchivedMemory(it.tags) }
            .sortedByDescending { it.updatedAt ?: it.createdAt ?: 0L }
            .map { it.id }
    }

    suspend fun searchForTool(assistantId: String, query: String, limit: Int): List<AssistantMemory> {
        val capped = limit.coerceIn(1, SEARCH_TOOL_LIMIT_MAX)
        val ranked = searchMemoriesRanked(assistantId, query, capped)
        if (ranked != null) return ranked
        // Words only from here on: no vectors read.
        val all = memoryDAO.memoriesWithoutVectors(assistantId)
        val entityNames = runCatching { memoryDAO.entityNamesByMemory(assistantId) }
            .getOrDefault(emptyList())
            .groupBy({ it.memoryId }, { it.entityName })
        val lexical = rankMemoryEntitiesLexical(all, query, capped, entityNamesByMemoryId = entityNames)
        if (lexical.isNotEmpty()) return lexical.map { it.toAssistantMemory() }
        // A blank query is browse-by-recency; the raw DAO order is
        // insertion order, which surfaced the oldest rows instead of the newest.
        return if (query.isBlank()) {
            all.sortedByDescending { it.updatedAt ?: it.createdAt ?: 0L }
                .take(capped)
                .map { it.toAssistantMemory() }
        } else {
            emptyList()
        }
    }

    /**
     * Phase 7b (M1) - consolidation for post-turn extraction: when a new item paraphrases
     * an existing memory in the same scope (cosine >= [MERGE_SIMILARITY_THRESHOLD] against
     * the current embedding model), merge instead of stacking a duplicate - the richer
     * (longer) text wins and the row keeps its id. Without an embedding path this degrades
     * to the exact-dup dedup inside [addMemory].
     * Memory plan 1.4 - a new row gets its belief from [provenance]; a merge into an existing row
     * (paraphrase or exact duplicate) is him saying it again: "said" evidence, once per chat.
     */
    suspend fun reconcileExtracted(
        assistantId: String,
        content: String,
        sourceConversationId: String? = null,
        provenance: Provenance? = null,
    ): AssistantMemory {
        val merged = runCatching { mergeIfParaphrase(assistantId, content, provenance) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
        if (merged != null) {
            saidAgain(merged, provenance, sourceConversationId)
            return merged
        }
        val (row, inserted) = addMemoryTracked(assistantId, content, sourceConversationId, provenance)
        if (!inserted) saidAgain(row, provenance, sourceConversationId)
        return row
    }

    private suspend fun mergeIfParaphrase(assistantId: String, content: String, provenance: Provenance? = null): AssistantMemory? =
        withContext(computeDispatcher) {
            // Every merge below needs a word of the same subject in both texts, so only rows that
            // share one can be a target, and only their vectors are read (a pool's vectors are
            // most of its bytes, and this runs once per new fact).
            val words = mergeCandidateWords(content)
            val rows = memoryDAO.memoriesWithoutVectors(assistantId).filter { row ->
                val own = mergeCandidateWords(row.content)
                own.isEmpty() || own.any { it in words }
            }
            if (rows.isEmpty()) return@withContext null
            val service = embeddingService
            val currentModelId = service?.currentModelId()
            val vector = if (service != null && currentModelId != null) service.embedText(content) else null
            val vectors: Map<Int, FloatArray> = if (vector == null) {
                emptyMap()
            } else {
                rows.filter { it.embeddingModel == currentModelId }.map { it.id }
                    .chunked(VECTOR_READ_CHUNK)
                    .flatMap { memoryDAO.getByIds(it) }
                    .mapNotNull { row ->
                        val blob = row.embedding?.takeIf { row.embeddingModel == currentModelId } ?: return@mapNotNull null
                        // A vector of another length is from another space: the row counts as un-embedded.
                        decodeFloats(blob).takeIf { it.size == vector.size }?.let { row.id to it }
                    }
                    .toMap()
            }
            // Each scale keeps its own best: a cosine 0.90 that then misses its 0.93 used to hide a
            // lexical 0.86 that passes its own bar, and the duplicate was stored.
            var bestCosine: MemoryEntity? = null
            var bestCosineScore = 0.0
            var bestLexical: MemoryEntity? = null
            var bestLexicalScore = 0.0
            for (row in rows) {
                val aligned = vectors[row.id]
                if (vector != null && aligned != null) {
                    val score = cosineSimilarity(vector, aligned)
                    if (score > bestCosineScore) {
                        bestCosineScore = score
                        bestCosine = row
                    }
                } else {
                    // L06-1 - rows the cosine arm cannot see (blob pending / failed embed /
                    // stale model / no embedding path at all) are still checked lexically so
                    // a paraphrase cannot stack while the embed is in flight or broken.
                    val score = memoryLexicalOverlap(row.content, content)
                    if (score >= MERGE_LEXICAL_THRESHOLD && score > bestLexicalScore) {
                        bestLexicalScore = score
                        bestLexical = row
                    }
                }
            }
            val cosineTarget = bestCosine?.takeIf { bestCosineScore >= mergeThresholdFor(currentModelId) }
            val bestIsLexical = cosineTarget == null
            val target = (if (bestIsLexical) bestLexical else cosineTarget) ?: return@withContext null
            // Axon's own inference (a journal page) never rewrites a row he said or wrote, nor is
            // appended to one: it becomes its own row (the weekly check-up may offer the merge).
            val inferredOntoHis = provenance?.source == BeliefSource.INFERRED && !isInferredRow(target.id)
            // A different date, number, name or negation is a different fact, whatever the score:
            // "Dentist appointment March 3" and "... March 5" share every word of 3+ letters, and
            // the new day used to be dropped below as a duplicate. The new text gets its own row.
            val knownNames = poolEntityNames(assistantId)
            val storedAnchors = memoryAnchorsOf(target.content, knownNames)
            val newAnchors = memoryAnchorsOf(content, knownNames)
            if (anchorsConflict(storedAnchors, newAnchors)) return@withContext null
            // A different subject is never a paraphrase, whatever the score: "my sister lives in
            // Lisbon" is not "I live in Lisbon". The two paths that LOSE text (dropping the new fact as
            // a duplicate, and overwriting the stored one) both require the same subject now; one
            // shared word used to be enough. Uncertain means a new row, which the weekly check-up
            // may offer to merge. Appending (below) loses nothing and keeps its own anchor check.
            val sameSubject = memoryContentsShareSubject(target.content, content)
            // Richer text wins; an equal-or-shorter paraphrase keeps the existing wording -
            // unless it carries real new information. A shorter text with >= 2
            // content tokens the stored one lacks (e.g. "after 6pm") used to be dropped
            // silently; append it (bounded) so the nuance survives.
            if (content.length <= target.content.length) {
                val known = memoryTokens(target.content)
                val novel = memoryTokens(content).count { it !in known }
                // Novelty alone is not enough: the shorter text
                // must also talk about the SAME subject/object as the stored row, otherwise
                // appending it fabricates a compound fact. See sharesMergeAnchor.
                if (novel >= 2 && sharesMergeAnchor(target.content, content)) {
                    if (inferredOntoHis) return@withContext null
                    // Bounded by the memory cap, not by twice the
                    // EXTRACTION budget: the old take(400 * 2) cut a stored memory that may hold
                    // 2,000 characters, losing its tail AND the nuance this branch exists to keep.
                    val joined = (target.content + " " + content.trim()).trim()
                    val mergedText = mergeWithinCap(target.content, content)
                    // A row edited meanwhile is not merged into: the new fact becomes its own row.
                    return@withContext updateContentIfUnchanged(
                        target.id,
                        expected = target.content,
                        content = mergedText,
                        scopeId = assistantId,
                        reason = if (mergedText.length < joined.length) "merge+trim" else "merge",
                    )
                }
                // Treating the new text as a duplicate drops it: only for the same subject, and
                // only when the stored text already holds every date, number and name it states
                // ("at 10" has no 3-letter word, so the novelty count above never sees it).
                if (!sameSubject || !anchorsCover(storedAnchors, newAnchors)) return@withContext null
                return@withContext target.toAssistantMemory()
            }
            // Replacing the stored text is only safe when both
            // sentences talk about the same subject/object. The append branch below and
            // consolidateDuplicates both check this; the replace branch did not, so a
            // high-cosine but DIFFERENT-subject memory silently overwrote a distinct fact on
            // the automatic, every-turn extraction path. No anchor -> not a merge: let the
            // caller create a new row instead.
            if (!sharesMergeAnchor(target.content, content)) return@withContext null
            if (!sameSubject) return@withContext null
            // Overwriting must not lose a date, number or name only the stored text holds.
            if (!anchorsCover(newAnchors, storedAnchors)) return@withContext null
            if (inferredOntoHis) return@withContext null
            updateContentIfUnchanged(target.id, expected = target.content, content = content, scopeId = assistantId, reason = "merge")
        }

    /** True when the row's belief says it is Axon's own inference; a row with no belief is taken as his. */
    internal suspend fun isInferredRow(id: Int): Boolean =
        try {
            beliefs?.view(id)?.source == BeliefSource.INFERRED
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "belief of #$id unreadable; the merge treats the row as his", e)
            false
        }

    /**
     * Every entity name in [assistantId]'s pool, so the merge guard ([memoryAnchorsOf]) also sees a
     * name that opens a sentence ("Sarah teaches now"). Empty when the read fails: capitalised
     * words, dates, numbers and negation still guard the merge.
     */
    private suspend fun poolEntityNames(assistantId: String): List<String> =
        try {
            memoryDAO.entityNamesByMemory(assistantId).map { it.entityName }.distinct()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "entity names for the merge guard could not be read", e)
            emptyList()
        }

    /** The text of memory [id] when it lives in [scopeId]'s pool; null when it is gone or elsewhere. */
    suspend fun contentInScope(id: Int, scopeId: String): String? =
        memoryDAO.getMemoryById(id)?.takeIf { it.assistantId == scopeId }?.content

    /** Wire-up round - embed rows missing a vector or from a previous model (settings "Re-index memories"). */
    suspend fun backfillEmbeddings(batchSize: Int = MemoryEmbeddingService.BACKFILL_BATCH): Int =
        embeddingService?.backfill(batchSize) ?: 0

    /** Tri-state variant for the re-index surface. */
    suspend fun backfillEmbeddingsDetailed(
        batchSize: Int = MemoryEmbeddingService.BACKFILL_BATCH,
    ): EmbeddingGateway.BackfillOutcome =
        embeddingService?.backfillDetailed(batchSize) ?: EmbeddingGateway.BackfillOutcome.NothingNeeded

    /** Id of the embedding model recall/search would use right now. */
    suspend fun embeddingModelId(): String? = embeddingService?.currentModelId()

    /**
     * Memory plan 3.4 - cosine between [text] and each of [ids] that holds a vector of the current
     * embedding model. Null when there is no embedding path (no model, or [text] could not be
     * embedded); a row without such a vector is left out, so the caller compares words for it.
     */
    suspend fun cosineToRows(text: String, ids: List<Int>): Map<Int, Double>? {
        val service = embeddingService ?: return null
        val modelId = service.currentModelId() ?: return null
        if (ids.isEmpty()) return emptyMap()
        val vector = service.embedText(text) ?: return null
        return withContext(computeDispatcher) {
            ids.distinct().chunked(500).flatMap { memoryDAO.getByIds(it) }.mapNotNull { row ->
                val blob = row.embedding?.takeIf { row.embeddingModel == modelId } ?: return@mapNotNull null
                row.id to cosineSimilarity(vector, decodeFloats(blob))
            }.toMap()
        }
    }

    private suspend fun rankForQuery(
        entities: List<MemoryEntity>,
        query: String,
        limit: Int,
        minSimilarity: Double = 0.0,
        secondaryQuery: String? = null,
        entityNamesByMemoryId: Map<Int, List<String>> = emptyMap(),
    ): List<MemoryEntity>? =
        rankForQueryRanked(entities, query, limit, minSimilarity, secondaryQuery, entityNamesByMemoryId)
            ?.map { it.entity }

    /**
     * Full ranked rows for callers that need the per-row signals: recall
     * filters no-signal filler rows out of the served set so a turn never stamps rows it
     * did not actually match (usage inflation used to reinforce itself).
     */
    private suspend fun rankForQueryRanked(
        entities: List<MemoryEntity>,
        query: String,
        limit: Int,
        minSimilarity: Double = 0.0,
        secondaryQuery: String? = null,
        entityNamesByMemoryId: Map<Int, List<String>> = emptyMap(),
        /** Time allowed for embedding [query] and [secondaryQuery]; past it the caller gets null. */
        embedBudgetMs: Long = Long.MAX_VALUE,
    ): List<RankedMemory>? =
        withContext(computeDispatcher) {
            val service = embeddingService ?: return@withContext null
            if (query.isBlank() || entities.isEmpty()) return@withContext null
            // Only blobs from the model that is current RIGHT NOW are rankable;
            // vectors from a previous model live in another space and would silently reorder
            // (or, on dimension mismatch, zero out) recall. Stale rows fall back to recency
            // until the backfill re-embeds them.
            val currentModelId = service.currentModelId() ?: return@withContext null
            if (entities.none { it.embedding != null && it.embeddingModel == currentModelId }) return@withContext null
            val vectors = kotlinx.coroutines.withTimeoutOrNull(embedBudgetMs) {
                val primary = service.embedText(query) ?: return@withTimeoutOrNull null
                // The follow-up arm embeds on its own (per-message cache works now).
                primary to secondaryQuery?.takeIf { it.isNotBlank() }?.let { service.embedText(it) }
            }
            // No vector in time (or none at all): keyword recall serves this turn.
            val (vector, secondaryVector) = vectors ?: return@withContext null
            // Rank the WHOLE candidate set and apply the floor
            // before truncating: ranking with `limit` first meant floor-passing rows beyond
            // the fused top-N were unreachable (search could return fewer/empty results
            // while strong matches existed).
            val ranked = rankMemoryEntitiesFull(
                entities, vector, entities.size, currentModelId,
                query = query, secondaryVector = secondaryVector,
                entityNamesByMemoryId = entityNamesByMemoryId,
                intentKinds = queryIntentKinds(query),
            )
            if (minSimilarity <= 0.0) {
                ranked.take(limit)
            } else {
                // SEARCH consumers: below-floor rows are "no strong match",
                // not results. Memory SOTA program - lexical hits also qualify when the
                // vector is weak. With >= 2 query tokens, ONE shared token is
                // not enough ("user" appears in most rows); require two, single-token
                // queries (short names) keep their one-hit bypass.
                val requiredHits = if (memoryQueryTokens(query).size >= 2) 2 else 1
                ranked.filter {
                    it.similarity >= minSimilarity ||
                        // A row matched by the follow-up message at floor
                        // strength is a real match even when the primary arm is weak.
                        it.secondarySimilarity >= minSimilarity ||
                        it.lexicalHits >= requiredHits
                }.take(limit)
            }
        }

    /**
     * Same contract as [updateContent]: a tool-issued delete must not reach
     * outside the calling pool. Null keeps the unscoped UI path.
     */
    /** Memory round - pin/unpin a row; [scopeId] keeps a tool-issued pin inside the pool. */
    suspend fun setPinned(id: Int, pinned: Boolean, scopeId: String? = null) {
        if (scopeId != null) {
            val old = memoryDAO.getMemoryById(id) ?: return
            require(old.assistantId == scopeId) { "Memory record #$id is outside this scope" }
        }
        memoryDAO.setPinned(id, pinned)
        // Pinned by hand: a pin suggestion waiting for it is answered yes.
        if (pinned) beliefWrite("pin #$id") { it.settlePinSuggestion(id, pinned = true) }
    }

    /**
     * The ids of [assistantId]'s memories a failed hypercorrection probe suggests pinning, for the
     * owner's memory check-up; empty without the real database.
     */
    suspend fun pinSuggestions(assistantId: String): Set<Int> {
        val ids = beliefs?.pinSuggestionIds().orEmpty()
        if (ids.isEmpty()) return emptySet()
        return ids.chunked(VECTOR_READ_CHUNK).flatMap { memoryDAO.getByIds(it) }
            .filter { it.assistantId == assistantId && !it.pinned }
            .mapTo(HashSet()) { it.id }
    }

    /** His answer to a pin suggestion: [pin] pins the row; either way it is not asked again. */
    suspend fun answerPinSuggestion(id: Int, pin: Boolean, scopeId: String? = null) {
        if (pin) setPinned(id, true, scopeId)
        beliefWrite("pin answer #$id") { it.answerPinSuggestion(id, pin) }
    }

    /**
     * Near-duplicate groups in [assistantId]'s pool: greedy clusters of non-pinned rows whose
     * cosine similarity against the current embedding model reaches its merge threshold AND that
     * share a subject ([memoryContentsShareSubject]). In each group the NEWEST row (by its last
     * update) is the one to keep: a later statement of the same fact is the current one. Null
     * when no embedding model is configured.
     */
    private suspend fun duplicateGroups(assistantId: String): List<DuplicateGroup>? = withContext(computeDispatcher) {
        val service = embeddingService ?: return@withContext null
        val currentModelId = service.currentModelId() ?: return@withContext null
        val rows = memoryDAO.getMemoriesOfAssistant(assistantId).filterNot { it.pinned }
        val withVectors = rows.mapNotNull { row ->
            val vector = row.embedding
                ?.takeIf { row.embeddingModel == currentModelId }
                ?.let { runCatching { decodeFloats(it) }.onFailure { e -> Log.w(TAG, "bad vector on #${row.id}", e) }.getOrNull() }
            vector?.let { row to it }
        }
        val groups = mutableListOf<DuplicateGroup>()
        val consumed = HashSet<Int>()
        // Anchors are computed only for rows that pass the cosine and subject tests.
        val knownNames = poolEntityNames(assistantId)
        val anchorsById = HashMap<Int, MemoryAnchors>()
        fun anchorsOf(row: MemoryEntity) = anchorsById.getOrPut(row.id) { memoryAnchorsOf(row.content, knownNames) }
        for (i in withVectors.indices) {
            // Cooperative checkpoint: the O(n^2) scan yields between outer iterations so it
            // stays cancellable and does not hog one Default worker to completion.
            yield()
            val (anchor, anchorVector) = withVectors[i]
            if (anchor.id in consumed) continue
            val cluster = mutableListOf(anchor)
            for (j in i + 1 until withVectors.size) {
                val (candidate, candidateVector) = withVectors[j]
                if (candidate.id in consumed) continue
                if (cosineSimilarity(anchorVector, candidateVector) >= mergeThresholdFor(currentModelId) &&
                    memoryContentsShareSubject(anchor.content, candidate.content) &&
                    // A different date, number, name or negation is never a duplicate - against any
                    // row already in the group, not only the first: "dentist" may sit beside both
                    // "dentist March 3" and "dentist March 5", which must not end up merged.
                    cluster.none { anchorsConflict(anchorsOf(it), anchorsOf(candidate)) }
                ) {
                    cluster += candidate
                }
            }
            if (cluster.size < 2) continue
            val keep = cluster.maxWithOrNull(compareBy({ it.updatedAt ?: it.createdAt ?: 0L }, { it.id }))!!
            // "Merge duplicates" merges every group in one tap: a row holding a date, number or name
            // the kept row lacks is left out of the group, or the tap would delete it.
            val remove = cluster.filter { it.id != keep.id && anchorsCover(kept = anchorsOf(keep), dropped = anchorsOf(it)) }
            if (remove.isEmpty()) continue
            groups += DuplicateGroup(keep, remove)
            consumed += keep.id
            consumed += remove.map { it.id }
        }
        groups
    }

    private class DuplicateGroup(val keep: MemoryEntity, val remove: List<MemoryEntity>)

    /**
     * Likely duplicates for the owner to decide on (the weekly memory check-up shows each with
     * Merge / Keep both). Nothing is changed here: memories are never merged away on their own
     * any more, because the "same subject" test can still be wrong. Null when no embedding
     * model is configured.
     */
    suspend fun suggestDuplicates(assistantId: String): List<DuplicateSuggestion>? =
        duplicateGroups(assistantId)?.flatMap { group ->
            group.remove.map { DuplicateSuggestion(remove = it.toAssistantMemory(), keep = group.keep.toAssistantMemory()) }
        }

    /**
     * Merges [removeId] into [keepId] in [scopeId]'s pool: the removed row's tags join the kept
     * one, its revision trail moves over and its entity links are copied over, and the row itself goes to "Recently
     * deleted" (restorable for 30 days). Returns false when either row is gone or outside the pool.
     */
    suspend fun mergeDuplicate(removeId: Int, keepId: Int, scopeId: String): Boolean {
        val merged = writeMutex.withLock {
            val remove = memoryDAO.getMemoryById(removeId) ?: return@withLock false
            val keep = memoryDAO.getMemoryById(keepId) ?: return@withLock false
            if (remove.assistantId != scopeId || keep.assistantId != scopeId || removeId == keepId) return@withLock false
            mergeIntoLocked(remove, keep.id)
            true
        }
        // A merged-away idea's weekly research watch stops now (outside the lock: it writes settings).
        if (merged) ideas?.stopWatching(removeId)
        return merged
    }

    /** Callers hold [writeMutex]. */
    /**
     * The entity links of [fromId], also on [toId]; run before [fromId] is deleted (the delete drops
     * them). Copied, not moved: the bin row keeps their ids, so a restore brings them back with the row.
     * A link [toId] already has is left as it is (the pair is unique). Callers hold [writeMutex].
     */
    private suspend fun copyEntityLinks(fromId: Int, toId: Int) {
        memoryDAO.entityIdsForMemory(fromId).forEach { entityId ->
            memoryDAO.insertEntityLink(MemoryEntityLinkEntity(memoryId = toId, entityId = entityId))
        }
    }

    private suspend fun mergeIntoLocked(remove: MemoryEntity, keepId: Int) {
        copyEntityLinks(fromId = remove.id, toId = keepId)
        deleteMemoryLocked(remove.id, reason = me.rerere.rikkahub.data.db.entity.MemoryTrashReason.MERGED)
        // Move the removed row's trail onto the kept one; the delete row stays on the dead id
        // (it holds the removed text, and moving it made the kept row's History open with
        // "Delete - <the other fact>" and injected that text as `previous`).
        memoryDAO.reassignNonDeleteRevisions(fromId = remove.id, toId = keepId)
        val removedTags = tagsOf(remove.tags)
        if (removedTags.isNotEmpty()) {
            val currentTags = tagsOf(memoryDAO.getMemoryById(keepId)?.tags)
            setTags(keepId, currentTags + removedTags)
        }
        // Memory plan 1.4 - the evidence for the removed row now speaks for the kept one.
        beliefWrite("merge #${remove.id} into #$keepId") { it.moveEvidence(remove.id, keepId) }
    }

    /**
     * The owner's explicit "Merge duplicates" button: merges every group at once, keeping the
     * newest row of each. Never called on a schedule. Everything merged away goes to "Recently
     * deleted", so a wrong merge can be undone.
     */
    suspend fun consolidateDuplicates(assistantId: String): MemoryConsolidationOutcome {
        val groups = duplicateGroups(assistantId) ?: return MemoryConsolidationOutcome.Unavailable
        val removedIds = mutableListOf<Int>()
        for (group in groups) {
            writeMutex.withLock {
                for (row in group.remove) {
                    if (memoryDAO.getMemoryById(row.id) == null) continue
                    mergeIntoLocked(row, group.keep.id)
                    removedIds += row.id
                }
            }
        }
        removedIds.forEach { ideas?.stopWatching(it) }
        val removed = removedIds.size
        return if (removed > 0) MemoryConsolidationOutcome.Merged(removed) else MemoryConsolidationOutcome.NoCandidates
    }

    /** "Recently deleted" for one pool, newest first. */
    suspend fun recentlyDeleted(assistantId: String): List<me.rerere.rikkahub.data.db.entity.MemoryTrashEntity> =
        memoryDAO.trashFor(listOf(assistantId))

    /**
     * Brings a memory back from "Recently deleted": a new row with its text, tags, pin and entity
     * links, and its revision trail re-attached. Returns null when the bin row is gone.
     */
    suspend fun restoreFromTrash(trashId: Long): AssistantMemory? {
        val row = memoryDAO.trashById(trashId) ?: return null
        val restored = restoreDeleted(
            assistantId = row.assistantId,
            memory = AssistantMemory(
                id = row.originalId,
                content = row.content,
                createdAt = row.createdAt,
                sourceConversationId = row.sourceConversationId,
                pinned = row.pinned,
                tags = row.tags,
            ),
            entityIds = row.entityIds.split(',').mapNotNull { it.trim().toLongOrNull() },
        )
        memoryDAO.deleteTrash(trashId)
        return restored
    }

    /**
     * The memory pools waiting in "Recently deleted" whose assistant is gone: a pool named by an
     * assistant id that [listedAssistantIds] no longer holds. Each with how many memories it holds
     * (its profile row not counted) and when the newest went. A deleted assistant's memories used
     * to sit there under its id, where no screen looked, until the bin emptied.
     */
    suspend fun deletedAssistantPoolsInBin(listedAssistantIds: Set<String>): List<me.rerere.rikkahub.data.db.dao.MemoryTrashPool> =
        memoryDAO.trashPools().filter { pool ->
            pool.assistantId != GLOBAL_MEMORY_ID &&
                !pool.assistantId.startsWith(PROFILE_SCOPE_PREFIX) &&
                pool.assistantId !in listedAssistantIds &&
                isAssistantId(pool.assistantId)
        }.mapNotNull { pool ->
            // Only what went with the assistant counts: a row he deleted, merged away or settled
            // in a conflict before was his decision and stays in the bin.
            val wiped = wipedWithAssistant(memoryDAO.trashFor(listOf(pool.assistantId)))
            if (wiped.isEmpty()) null else me.rerere.rikkahub.data.db.dao.MemoryTrashPool(pool.assistantId, wiped.size, wiped.maxOf { it.deletedAt })
        }

    /**
     * The rows of [rows], all of one pool, that went with their assistant: wiped
     * ([MemoryTrashReason.WIPED]) within [ASSISTANT_WIPE_SPAN_MS] of that pool's newest wipe. Rows
     * he deleted one by one, merged away or lost in a conflict are not, and neither is an earlier
     * "forget everything" of that assistant.
     */
    private fun wipedWithAssistant(
        rows: List<me.rerere.rikkahub.data.db.entity.MemoryTrashEntity>,
    ): List<me.rerere.rikkahub.data.db.entity.MemoryTrashEntity> {
        val wiped = rows.filter { it.reason == me.rerere.rikkahub.data.db.entity.MemoryTrashReason.WIPED.wire }
        val newest = wiped.maxOfOrNull { it.deletedAt } ?: return emptyList()
        return wiped.filter { it.deletedAt >= newest - ASSISTANT_WIPE_SPAN_MS }
    }

    /** An assistant's pool is named by its id; other pools (the shared one, profiles) are not. */
    private fun isAssistantId(pool: String): Boolean =
        try {
            kotlin.uuid.Uuid.parse(pool)
            true
        } catch (e: IllegalArgumentException) {
            false
        }

    /**
     * Brings back the memories of pool [deadPool] that went with its assistant
     * ([wipedWithAssistant]) into [into]: its own pool when its assistant is listed again (its
     * "About the user" row comes back too), else the shared pool, each row tagged [note] so he can
     * tell where it came from (that profile row stays in the bin: the shared pool has its own).
     * Text, pin and tags come back as they were, with the revision trail and the belief; links to
     * people and places follow by name. Returns how many memories came back.
     */
    suspend fun restorePoolFromBin(deadPool: String, into: String, note: String? = null): Int {
        val ownPool = into == deadPool
        val names = memoryDAO.allEntities().associate { it.id to it.name }
        // Each pool's own newest wipe, as the bin lists it: a deletion resumed later may wipe the
        // profile row long after the memories, and must not leave them out.
        val profile = if (ownPool) wipedWithAssistant(memoryDAO.trashFor(listOf(profileScopeOf(deadPool)))) else emptyList()
        val batch = wipedWithAssistant(memoryDAO.trashFor(listOf(deadPool))) + profile
        var restored = 0
        for (row in batch) {
            val entityIds = row.entityIds.split(',').mapNotNull { it.trim().toLongOrNull() }
            val back = restoreDeleted(
                assistantId = if (row.assistantId == deadPool) into else row.assistantId,
                memory = AssistantMemory(
                    id = row.originalId,
                    content = row.content,
                    createdAt = row.createdAt,
                    sourceConversationId = row.sourceConversationId,
                    pinned = row.pinned,
                    tags = row.tags,
                ),
                // Entities belong to a pool: into another pool they are found or made by name there.
                entityIds = if (ownPool) entityIds else emptyList(),
            )
            memoryDAO.deleteTrash(row.id)
            if (!ownPool) {
                val linked = entityIds.mapNotNull { names[it] }
                if (linked.isNotEmpty()) attachEntities(back.id, into, linked)
                // First, so a row that already has five tags of his keeps this one.
                if (!note.isNullOrBlank()) writeMutex.withLock { setTags(back.id, listOf(note) + tagsOf(memoryDAO.getMemoryById(back.id)?.tags)) }
            }
            if (!row.assistantId.startsWith(PROFILE_SCOPE_PREFIX)) restored++
        }
        return restored
    }

    /** Empties the bin of anything older than [TRASH_KEEP_MS]. */
    suspend fun pruneTrash(nowMs: Long = System.currentTimeMillis()): Int =
        memoryDAO.pruneTrash(nowMs - TRASH_KEEP_MS)

    /**
     * The text of memories gone for good (not live, no longer in "Recently deleted"): their
     * revisions, the `delete` one with the last text included, stayed in every backup forever.
     * Run after [pruneTrash]; under the write lock, so a restore cannot land between. Returns how
     * many revisions went.
     */
    suspend fun pruneRevisionOrphans(): Int = writeMutex.withLock { memoryDAO.pruneOrphanRevisions() }

    /**
     * Memory plan 1.4 - drops belief, evidence and idea rows of memories gone for good: not live
     * and no longer in "Recently deleted". Run after [pruneTrash]. Under the write lock, so no
     * insert or restore moves rows between the read of the ids and the prune. Returns how many
     * memories' rows went (0 without the real database).
     */
    suspend fun pruneBeliefOrphans(): Int {
        val dao = database?.beliefDao() ?: return 0
        val ledger = beliefs ?: return 0
        return writeMutex.withLock {
            val live = dao.liveMemoryIds().toSet()
            val trash = dao.trashedMemoryIds().toSet()
            // A watched idea gone for good stops its weekly research run before its row goes.
            ideas?.let { ideaMemory ->
                dao.ideaMemoryIds().filter { it !in live && it !in trash }.forEach { ideaMemory.stopWatching(it) }
            }
            ledger.pruneOrphans(liveIds = live, trashOriginalIds = trash)
        }
    }

    /** Memory plan 1.4 - the nightly belief backfill ([BeliefBackfill]); 0 without the real database. */
    suspend fun backfillBeliefs(nowMs: Long = System.currentTimeMillis()): Int {
        val dao = database?.beliefDao() ?: return 0
        return BeliefBackfill.run(dao, memoryDAO, nowMs)
    }

    /**
     * Resolve a conflict pair: the survivor takes the newer text, then under
     * one write lock its tags merge, the loser's entity links are copied over, the loser is
     * revision-aware deleted and its whole trail is re-pointed at the survivor (mirrors
     * [consolidateDuplicates]). The old VM chain (updateContent -> deleteMemory in one
     * runCatching) dropped the losing row's trail under a dead id, discarded its
     * tags/links, and could crash between the two calls with both rows left live.
     */
    suspend fun resolveConflict(survivorId: Int, sourceId: Int, newContent: String): Boolean {
        val survivor = memoryDAO.getMemoryById(survivorId) ?: return false
        val source = memoryDAO.getMemoryById(sourceId) ?: return false
        // The entire pair resolution is ONE database transaction: a
        // crash between the content update and the tag/link/revision moves used to leave a
        // half-resolved pair (survivor updated, loser still live or its trail orphaned under a
        // dead id). Lock first, then the transaction (see [writeMutex]).
        val resolvedPair = writeMutex.withLock {
            val resolved = inWriteTransaction {
                updateContentLocked(survivorId, newContent, scopeId = null, reason = "conflict")
                val mergedTags = (tagsOf(survivor.tags) + tagsOf(source.tags)).distinct()
                if (mergedTags.isNotEmpty()) setTags(survivorId, mergedTags)
                // Copied, not moved: moved, the bin row kept no links and a restore came back without them.
                copyEntityLinks(fromId = sourceId, toId = survivorId)
                deleteMemoryLocked(sourceId, reason = me.rerere.rikkahub.data.db.entity.MemoryTrashReason.CONFLICT)
                // The delete above preserved the loser's final text as a
                // `delete`-reason revision. Moving it onto the survivor (reassignRevisions) put
                // the deleted fact in the survivor's History, where every revision is offered a
                // Restore button - one tap wrote the loser's text into the live row. Keep the
                // delete row on the dead id, exactly as consolidateDuplicates already does.
                memoryDAO.reassignNonDeleteRevisions(fromId = sourceId, toId = survivorId)
                true
            }
            // Memory plan 1.4 - after the commit: the loser's evidence moves to the survivor.
            if (resolved) beliefWrite("conflict #$sourceId into #$survivorId") { it.moveEvidence(sourceId, survivorId) }
            resolved
        }
        // The losing idea's weekly research watch stops now (outside the lock: it writes settings).
        if (resolvedPair) ideas?.stopWatching(sourceId)
        return resolvedPair
    }

    suspend fun deleteMemory(id: Int, scopeId: String? = null): Boolean {
        // The public delete serializes on the write lock (it used to race
        // updates/merges: a delete interleaved into an in-flight update could lose the
        // revision write); the lock-free primitive backs callers that already hold it.
        val deleted = writeMutex.withLock {
            // Read first: the delete drops the links that lead to the row's copies.
            val row = memoryDAO.getMemoryById(id)
            val entityIds = if (row == null) emptyList() else memoryDAO.entityIdsForMemory(id)
            deleteMemoryLocked(id, scopeId).also { gone ->
                // Not cancellable: a screen closed right after the tap must not leave the copies behind.
                if (gone && row != null) withContext(NonCancellable) { forgetCopiesLocked(row, entityIds) }
            }
        }
        // A deleted idea's weekly research watch stops with it (a restore from the bin leaves it off).
        if (deleted) ideas?.stopWatching(id)
        // A pin suggestion for it goes too: it must not hold one of the places.
        if (deleted) beliefWrite("pin suggestion of #$id") { it.settlePinSuggestion(id, pinned = false) }
        return deleted
    }

    /**
     * Takes back what was written from [row], a memory he just deleted: the nightly summaries of the
     * names it was linked to ([entityIds]), which the next night writes again without it, and what it
     * said in its pool's profile. No model call and no embedding. A deleted summary has no copies: the
     * memories it retold are still there. A failure is logged and the delete stands; the nightly
     * profile build is told what was deleted ([deletedFacts]). Callers must hold [writeMutex].
     */
    private suspend fun forgetCopiesLocked(row: MemoryEntity, entityIds: List<Long>) {
        if (row.assistantId.startsWith(PROFILE_SCOPE_PREFIX) || isInsightMemory(row.tags)) return
        copyWrite("summaries of #${row.id}") {
            entityIds.flatMap { memoryDAO.memoriesForEntity(it) }
                .filter { it.assistantId == row.assistantId && isInsightMemory(it.tags) }
                .distinctBy { it.id }
                .forEach { memoryDAO.eraseMemory(it.id) }
        }
        copyWrite("profile after #${row.id}") { forgetInProfileLocked(row) }
    }

    private suspend fun forgetInProfileLocked(row: MemoryEntity) {
        val profile = profileRowOf(row.assistantId) ?: return
        val left = withContext(computeDispatcher) {
            val said = factWords(profile.content)
            // Most deletes: the profile holds no word of it, and the pool is not read.
            if (factWords(row.content).none { said.holdsWord(it) }) return@withContext profile.content
            forgetInProfile(profile.content, row.content, factsOf(row.assistantId))
        }
        when {
            left == profile.content -> Unit
            left.isBlank() -> deleteMemoryLocked(profile.id)
            // Not through updateContentLocked: that sends the text off to be embedded.
            else -> memoryDAO.updateContentWithRevision(profile.id, left, System.currentTimeMillis(), "forget")
        }
    }

    /**
     * Undo of a delete ([original] is the memory's old id, [restored] its new one): the profile gets
     * back the text the delete took out of it, when that was the profile's last change. Callers must
     * hold [writeMutex].
     */
    private suspend fun undoForgetLocked(assistantId: String, original: Int, restored: Int, content: String) {
        val profile = profileRowOf(assistantId) ?: return undoEmptiedProfileLocked(assistantId, original, restored, content)
        val before = memoryDAO.revisionsFor(profile.id).firstOrNull()?.takeIf { it.reason == "forget" } ?: return
        val sameForget = withContext(computeDispatcher) {
            forgetInProfile(before.content, content, factsOf(assistantId, except = restored)) == profile.content
        }
        if (sameForget) memoryDAO.updateContentWithRevision(profile.id, before.content, System.currentTimeMillis(), "restore")
    }

    /** The profile said nothing else, so the delete took all of it: its row comes back from the bin. */
    private suspend fun undoEmptiedProfileLocked(assistantId: String, original: Int, restored: Int, content: String) {
        val scope = profileScopeOf(assistantId)
        val deleted = me.rerere.rikkahub.data.db.entity.MemoryTrashReason.DELETED.wire
        // Only a memory he deleted himself emptied it. One wiped with its assistant did not: that
        // profile was wiped too, and [restorePoolFromBin] brings it back on its own.
        val deletedAt = memoryDAO.trashFor(listOf(assistantId))
            .firstOrNull { it.originalId == original && it.reason == deleted }?.deletedAt ?: return
        // Not one that was gone before the memory was.
        val emptied = memoryDAO.trashFor(listOf(scope)).firstOrNull()
            ?.takeIf { it.reason == deleted && it.deletedAt >= deletedAt } ?: return
        val sameForget = withContext(computeDispatcher) {
            forgetInProfile(emptied.content, content, factsOf(assistantId, except = restored)).isBlank()
        }
        if (!sameForget) return
        val id = memoryDAO.insertMemory(
            MemoryEntity(assistantId = scope, content = emptied.content, createdAt = emptied.createdAt, updatedAt = System.currentTimeMillis()),
        ).toInt()
        memoryDAO.reassignRevisions(emptied.originalId, id)
        memoryDAO.deleteTrash(emptied.id)
    }

    private suspend fun profileRowOf(assistantId: String): MemoryEntity? =
        memoryDAO.getMemoriesOfAssistant(profileScopeOf(assistantId)).firstOrNull()

    /** The text of [assistantId]'s live memories, without the nightly summaries: those only retell the others. */
    private suspend fun factsOf(assistantId: String, except: Int? = null): List<String> =
        memoryDAO.memoriesWithoutVectors(assistantId)
            .filter { it.id != except && !isInsightMemory(it.tags) }
            .map { it.content }

    /** A write to a copy of a memory. It never fails the delete or the undo it follows: logged. */
    private suspend fun copyWrite(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "a deleted memory's copy was not updated ($what)", e)
        }
    }

    /**
     * What he deleted himself from [assistantId]'s pool since [sinceMs] and is still in "Recently
     * deleted", newest first. Not a nightly summary, and not one that a live memory says (he took the
     * delete back, or said it again).
     */
    suspend fun deletedFacts(assistantId: String, sinceMs: Long = 0L): List<String> = deletedTexts(assistantId, sinceMs, ::stillSays)

    /**
     * [deletedFacts] for a writer that reads an old chat: only the very same memory, live again, takes
     * one off the list. "Gave up learning German" does not make "is learning German" true again.
     */
    suspend fun factsNotToSaveAgain(assistantId: String): List<String> = deletedTexts(assistantId, 0L, ::sameFact)

    private suspend fun deletedTexts(assistantId: String, sinceMs: Long, saidBy: (live: String, deleted: String) -> Boolean): List<String> {
        val gone = memoryDAO.trashFor(listOf(assistantId)).filter {
            it.deletedAt >= sinceMs && !isInsightMemory(it.tags) &&
                it.reason == me.rerere.rikkahub.data.db.entity.MemoryTrashReason.DELETED.wire
        }
        if (gone.isEmpty()) return emptyList()
        return withContext(computeDispatcher) {
            val live = factsOf(assistantId)
            gone.map { it.content }.distinct().filter { text -> live.none { saidBy(it, text) } }
        }
    }

    /**
     * Whether a text is a fact he deleted from [assistantId]'s pool ([sameFact]), for a writer that
     * reads an old chat (compaction) instead of his new words. Strict on purpose: a new fact often
     * names the old one ("cancelled the plan" after "pays for the plan"), or repeats all of it
     * ("postponed moving to Munich"), and must be saved. The model is told what he deleted.
     */
    suspend fun deletedFactCheck(assistantId: String): (String) -> Boolean {
        val deleted = factsNotToSaveAgain(assistantId)
        return { text -> deleted.any { sameFact(it, text) } }
    }

    /**
     * The same words, dates and numbers, case, order and punctuation apart. Every word counts, "to"
     * and "from" too: a text with one word more or less may be the news about the fact. The numbers
     * are compared on their own, because as words "5" and "5.5" are the same.
     */
    private fun sameFact(a: String, b: String): Boolean {
        if (normalizeMemoryContent(a) == normalizeMemoryContent(b)) return true
        if (memoryLexicalWords(a, null) != memoryLexicalWords(b, null)) return false
        val first = memoryAnchorsOf(a)
        val second = memoryAnchorsOf(b)
        return first.dates == second.dates && first.numbers == second.numbers
    }

    /** Whether the [live] memory still says what the [deleted] one did, with more detail or less: what the merge takes for a paraphrase. */
    private fun stillSays(live: String, deleted: String): Boolean =
        sameFact(live, deleted) ||
            (memoryLexicalOverlap(live, deleted) >= MERGE_LEXICAL_THRESHOLD &&
                memoryContentsShareSubject(live, deleted) &&
                !anchorsConflict(memoryAnchorsOf(live), memoryAnchorsOf(deleted)))

    /** When the nightly build last wrote [profile]: its newest "synthesis" rewrite, else its first version. */
    suspend fun profileBuiltAt(profile: AssistantMemory): Long? =
        memoryDAO.lastRevisedAt(profile.id, "synthesis") ?: profile.createdAt

    /**
     * Whether [profile]'s text is the nightly build's: one wrote it, and he has not edited it since. A
     * profile he wrote himself has no "synthesis" rewrite (and one the first build made looks the same).
     */
    suspend fun profileWrittenByBuild(profile: AssistantMemory): Boolean {
        val builtAt = memoryDAO.lastRevisedAt(profile.id, "synthesis") ?: return false
        val editedAt = memoryDAO.lastRevisedAt(profile.id, "edit") ?: return true
        return editedAt < builtAt
    }

    /**
     * [profile], written by the model just now, without what he deleted since [sinceMs]: the model may
     * have kept it, or he deleted it while the call ran.
     */
    suspend fun withoutDeletedFacts(memoryScope: String, profile: String, sinceMs: Long): String {
        val deleted = deletedFacts(memoryScope, sinceMs)
        if (deleted.isEmpty()) return profile
        return withContext(computeDispatcher) {
            val kept = factsOf(memoryScope).map { factWords(it) }
            withoutFacts(profile, deleted.flatMap { forgottenFacts(it, kept) })
        }
    }

    /**
     * The nightly build was told what he had deleted and wrote the profile without it ([before] is the
     * text it replaced): noted as a "forget" too, so chats that still hold the old text send it no more.
     */
    suspend fun markProfileForgot(memoryScope: String, before: String) {
        writeMutex.withLock {
            val profile = profileRowOf(memoryScope)
            if (profile != null && profile.content != before) {
                val now = System.currentTimeMillis()
                memoryDAO.insertRevision(
                    MemoryRevisionEntity(memoryId = profile.id, content = before, validTo = now, reason = "forget", createdAt = now),
                )
            }
        }
    }

    /** When [memoryScope]'s profile last lost something he deleted; null when it never did. */
    suspend fun profileForgotAt(memoryScope: String): Long? = memoryDAO.profileForgotAt(profileScopeOf(memoryScope))

    /** Lock-free delete primitive; callers must hold [writeMutex]. */
    private suspend fun deleteMemoryLocked(
        id: Int,
        scopeId: String? = null,
        reason: me.rerere.rikkahub.data.db.entity.MemoryTrashReason = me.rerere.rikkahub.data.db.entity.MemoryTrashReason.DELETED,
    ): Boolean {
        if (scopeId != null) {
            val old = memoryDAO.getMemoryById(id) ?: return false
            require(old.assistantId == scopeId) { "Memory record #$id is outside this scope" }
        }
        // Memory SOTA program - the final text is preserved as a delete revision before the
        // row disappears (the undo path can reattach the trail to a restored id).
        // False when the id does not exist, so the memory tool
        // can report a no-op instead of success.
        return memoryDAO.deleteMemoryWithRevision(id, System.currentTimeMillis(), reason)
    }

    /**
     * Memory SOTA program - make an older revision current again; the replaced (current)
     * text lands in the trail with reason "restore", so history stays append-only.
     */
    suspend fun restoreRevision(memoryId: Int, revisionId: Long): AssistantMemory? {
        val revision = memoryDAO.getRevision(revisionId) ?: return null
        if (revision.memoryId != memoryId) return null
        return updateContent(memoryId, revision.content, reason = "restore")
    }

    /**
     * Memory SOTA program - newest revision per memory among [ids] superseded since
     * [sinceMs]; recall teaches "was X -> now Y" for recent changes only.
     */
    suspend fun recentSupersessions(ids: List<Int>, sinceMs: Long): Map<Int, Supersession> {
        if (ids.isEmpty()) return emptyMap()
        return memoryDAO.recentRevisionsFor(ids, sinceMs)
            .groupBy { it.memoryId }
            .mapValues { (_, revisions) ->
                val newest = revisions.first()
                Supersession(newest.content, newest.validTo, newest.reason)
            }
    }

    /** Memory SOTA program - one memory's full trail, newest first (detail sheet). */
    suspend fun revisionsFor(memoryId: Int): List<MemoryRevisionEntity> =
        memoryDAO.revisionsFor(memoryId)

    /** Memory SOTA program - review queue: acknowledge a stale row (snoozes it [REVIEW_SNOOZE_MS]). */
    suspend fun markReviewed(id: Int) {
        memoryDAO.setReviewedAt(id, System.currentTimeMillis())
    }

    // ---- Memory SOTA program (v41) - entities, links, tags ----

    /** Normalize a tag: trimmed, collapsed, lowercased, max 20 chars. */
    internal fun normalizeTag(raw: String): String =
        raw.trim().lowercase().replace(Regex("\\s+"), " ").take(20)

    private fun tagsOf(raw: String?): List<String> =
        raw?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

    /** Replace a memory's tags with the normalized, capped set. */
    suspend fun setTags(id: Int, tags: List<String>) {
        // The app's own marks keep their full length (a slot name runs past the owner's 20-char cap).
        val cleaned = tags.map { raw ->
            val lowered = raw.trim().lowercase()
            if (me.rerere.rikkahub.data.ai.memory.isSystemMemoryTag(lowered)) lowered.take(SYSTEM_TAG_MAX_CHARS) else normalizeTag(raw)
        }.filter { it.length >= 2 }.distinct()
        // The cap is for the owner's tags. The app's marks (archive, stale, kind, importance, slot,
        // event, accepted advice) ride on top of it, one of each kind, so marking a row never
        // pushes one of the owner's tags out.
        val flags = listOf(
            ARCHIVED_TAG,
            me.rerere.rikkahub.data.ai.memory.STALE_TAG,
            me.rerere.rikkahub.data.ai.memory.ASSISTANT_SOURCE_TAG,
            me.rerere.rikkahub.data.ai.memory.ASKED_TAG,
        )
        val singles = listOf(
            KIND_TAG_PREFIX,
            me.rerere.rikkahub.data.ai.memory.IMPORTANCE_TAG_PREFIX,
            me.rerere.rikkahub.data.ai.memory.SLOT_TAG_PREFIX,
            me.rerere.rikkahub.data.ai.memory.EVENT_TAG_PREFIX,
        )
        val system = flags.filter { it in cleaned } + singles.mapNotNull { prefix -> cleaned.firstOrNull { it.startsWith(prefix) } }
        val user = cleaned.filterNot { me.rerere.rikkahub.data.ai.memory.isSystemMemoryTag(it) }.take(MAX_MEMORY_TAGS)
        memoryDAO.setTags(id, (system + user).joinToString(",").takeIf { it.isNotEmpty() })
    }

    /** Phase 4 - set a memory's type tag; system tags go first so the tag cap never drops them. */
    suspend fun setKind(id: Int, kind: String) = replaceSystemTag(id, KIND_TAG_PREFIX, KIND_TAG_PREFIX + kind)

    /** D1 - how much a memory matters (1 minor, 2 ordinary, 3 key), as a system tag. */
    suspend fun setImportance(id: Int, level: Int) = replaceSystemTag(
        id,
        me.rerere.rikkahub.data.ai.memory.IMPORTANCE_TAG_PREFIX,
        me.rerere.rikkahub.data.ai.memory.importanceTag(level),
    )

    /** M2 - what the fact is one value of; the slot is how a newer value finds the older one. */
    suspend fun setSlot(id: Int, slot: String) =
        replaceSystemTag(id, me.rerere.rikkahub.data.ai.memory.SLOT_TAG_PREFIX, me.rerere.rikkahub.data.ai.memory.SLOT_TAG_PREFIX + slot)

    /** M2 - mark (or clear) a row a newer one may have replaced. */
    suspend fun setSuspectStale(id: Int, stale: Boolean) =
        replaceSystemTag(id, me.rerere.rikkahub.data.ai.memory.STALE_TAG, me.rerere.rikkahub.data.ai.memory.STALE_TAG.takeIf { stale })

    /** M3 - the day the event the row is about happens or happened. */
    suspend fun setEventDate(id: Int, day: java.time.LocalDate) =
        replaceSystemTag(id, me.rerere.rikkahub.data.ai.memory.EVENT_TAG_PREFIX, me.rerere.rikkahub.data.ai.memory.EVENT_TAG_PREFIX + day)

    /** M7b - the owner was asked how this event went, or said not to ask. */
    suspend fun markAsked(id: Int) = replaceSystemTag(
        id,
        me.rerere.rikkahub.data.ai.memory.ASKED_TAG,
        me.rerere.rikkahub.data.ai.memory.ASKED_TAG,
    )

    /** M6 - the row is advice the assistant gave that the owner accepted. */
    suspend fun markFromAssistant(id: Int) = replaceSystemTag(
        id,
        me.rerere.rikkahub.data.ai.memory.ASSISTANT_SOURCE_TAG,
        me.rerere.rikkahub.data.ai.memory.ASSISTANT_SOURCE_TAG,
    )

    /**
     * M2 - a new value of [slot] was saved as [newId]: every other live row of the assistant holding
     * a value of the same slot is marked possibly outdated. Nothing is replaced or deleted; the owner
     * settles it. Returns the ids marked.
     */
    suspend fun markOlderSlotValues(assistantId: String, slot: String, newId: Int): List<Int> {
        val older = getMemoriesOfAssistant(assistantId).filter { row ->
            row.id != newId &&
                me.rerere.rikkahub.data.ai.memory.memorySlotOf(row.tags) == slot &&
                !me.rerere.rikkahub.data.ai.memory.isSuspectStale(row.tags) &&
                !isArchivedMemory(row.tags)
        }
        older.forEach { setSuspectStale(it.id, true) }
        return older.map { it.id }
    }

    /** Phase 4 - archive (kept, searchable, not injected) or bring back a memory. */
    suspend fun setArchived(id: Int, archived: Boolean) =
        replaceSystemTag(id, ARCHIVED_TAG, ARCHIVED_TAG.takeIf { archived })

    /**
     * The owner brings an archived memory back. It also counts as reviewed now: taking the mark
     * off alone left the row as untouched as before, and the next night's decay archived it again.
     */
    suspend fun bringBack(id: Int, nowMs: Long = System.currentTimeMillis()) {
        setArchived(id, false)
        memoryDAO.setReviewedAt(id, nowMs)
    }

    private suspend fun replaceSystemTag(id: Int, prefix: String, tag: String?) {
        writeMutex.withLock {
            val others = tagsOf(memoryDAO.getMemoryById(id)?.tags).filterNot { it.startsWith(prefix) }
            setTags(id, listOfNotNull(tag) + others)
        }
    }

    /**
     * Phase 4 - the nightly decay: rows untouched for 90 days, unpinned and rarely used, move
     * to the archive; an archived row that was used, edited or pinned again comes back. Profile
     * rows are never touched. Returns (archived, restored).
     */
    suspend fun decayPass(nowMs: Long = System.currentTimeMillis()): Pair<Int, Int> {
        var archived = 0
        var restored = 0
        memoryDAO.decayRows(PROFILE_SCOPE_PREFIX + "%").forEach { row ->
            // A row with no date at all predates the timestamp columns: its age is unknown, not
            // ancient, so it never fades (and one an older build archived comes back).
            val touched = listOfNotNull(
                row.lastUsedAt?.takeIf { it > 0L },
                row.updatedAt,
                row.createdAt,
                row.reviewedAt,
            ).maxOrNull()
            // Who someone is and what the owner likes stay true without being used.
            // An allergy or a medication stays known even untouched for months (and one an
            // older build archived comes back).
            val lasting = memoryKindOf(row.tags) in ARCHIVE_EXEMPT_KINDS ||
                me.rerere.rikkahub.data.ai.memory.mentionsHealth(row.content) ||
                me.rerere.rikkahub.data.ai.memory.memoryImportanceOf(row.tags) == me.rerere.rikkahub.data.ai.memory.IMPORTANCE_HIGH
            val stale = !lasting && touched != null && shouldArchiveMemory(row.pinned, row.usedCount, touched, nowMs)
            val isArchived = isArchivedMemory(row.tags)
            if (stale && !isArchived) {
                setArchived(row.id, true)
                archived++
            } else if (!stale && isArchived) {
                setArchived(row.id, false)
                restored++
            }
        }
        return archived to restored
    }

    /** Union the given tags into the memory's current set. */
    suspend fun mergeTags(id: Int, tags: List<String>) {
        // Serialize the read-modify-write: concurrent unions
        // could lose tags (only addMemory/restoreDeleted held the write lock).
        writeMutex.withLock {
            val current = memoryDAO.getMemoryById(id)?.tags
            setTags(id, tagsOf(current) + tags)
        }
    }

    /**
     * Memory SOTA program - find-or-create entities for [names] and link them to the
     * memory. Idempotent through the unique indices; the display spelling keeps the first
     * seen casing, and a lost insert race re-reads the winner's row.
     */
    suspend fun attachEntities(memoryId: Int, assistantId: String, names: List<String>) {
        // The link must join two rows of the SAME assistant. The DAO query
        // now filters on that at read time; refusing the write here keeps the table itself clean,
        // so a later reader that forgets the predicate still cannot see across pools.
        val owner = memoryDAO.assistantIdOfMemory(memoryId)
        if (owner != assistantId) {
            Log.w(TAG, "attachEntities: memory $memoryId belongs to '$owner', not '$assistantId'; refusing")
            return
        }
        val now = System.currentTimeMillis()
        names.map { it.trim().replace(Regex("\\s+"), " ") }
            .filter { it.length in 2..40 }
            .distinctBy { normalizeEntityName(it) }
            .take(MAX_MEMORY_ENTITIES)
            .forEach { display ->
                val normalized = normalizeEntityName(display).take(40)
                val existing = memoryDAO.getEntityByNormalized(assistantId, normalized)
                val entityId = existing?.id ?: runCatching {
                    memoryDAO.insertEntity(
                        MemoryEntityRow(
                            assistantId = assistantId,
                            name = display,
                            normalizedName = normalized,
                            createdAt = now,
                            updatedAt = now,
                        )
                    )
                }.getOrElse { memoryDAO.getEntityByNormalized(assistantId, normalized)?.id ?: return@forEach }
                memoryDAO.insertEntityLink(MemoryEntityLinkEntity(memoryId = memoryId, entityId = entityId))
            }
    }

    /**
     * D4 - every name in [assistantId]'s pool with its memories split into sources and its live
     * summary. A summary the owner deleted (seen in the bin) marks its name for good, so the
     * nightly pass never writes it again once the bin has been emptied.
     */
    suspend fun insightGroups(assistantId: String): List<me.rerere.rikkahub.data.ai.memory.MemoryInsights.Group> {
        val deletedFor = memoryDAO.trashFor(listOf(assistantId))
            .filter { it.reason == me.rerere.rikkahub.data.db.entity.MemoryTrashReason.DELETED.wire && isInsightMemory(it.tags) }
            .flatMapTo(HashSet()) { row -> row.entityIds.split(',').mapNotNull { it.trim().toLongOrNull() } }
        return memoryDAO.entitiesOfAssistant(assistantId).mapNotNull { entity ->
            val rows = memoryDAO.memoriesForEntity(entity.id).map { it.toAssistantMemory() }
            // M4 - one summary of two people would blend them: wait for the owner's split or "same person".
            if (me.rerere.rikkahub.data.ai.memory.entityAmbiguous(entity.type, rows.map { it.content })) return@mapNotNull null
            val insight = rows.firstOrNull { isInsightMemory(it.tags) }
            if (insight == null && entity.id in deletedFor && !me.rerere.rikkahub.data.ai.memory.entityNoInsight(entity.type)) {
                memoryDAO.setEntityType(entity.id, me.rerere.rikkahub.data.ai.memory.withNoInsight(entity.type))
            }
            me.rerere.rikkahub.data.ai.memory.MemoryInsights.Group(
                entityId = entity.id,
                name = entity.name,
                sources = rows.filter { !isInsightMemory(it.tags) && !isArchivedMemory(it.tags) },
                insight = insight,
                dismissed = me.rerere.rikkahub.data.ai.memory.entityNoInsight(entity.type) || entity.id in deletedFor,
            )
        }
    }

    /**
     * Whether every memory [job] was written from, and the summary it rewrites, is still there: he may
     * have deleted one while the model wrote, and the new summary would keep what it said.
     */
    suspend fun insightJobStands(job: me.rerere.rikkahub.data.ai.memory.MemoryInsights.Job): Boolean {
        val ids = job.sources.map { it.id } + listOfNotNull(job.insightId)
        return memoryDAO.getByIds(ids).size == ids.size
    }

    /** D4 - writes a summary (or rewrites [insightId]) linked to [name]; its sources stay as they are. */
    suspend fun saveInsight(assistantId: String, name: String, insightId: Int?, content: String): AssistantMemory {
        if (insightId != null) return updateContent(insightId, content, scopeId = assistantId, reason = "insight")
        // Axon's own summary: inferred, so it never counts as something he said.
        val row = addMemory(assistantId, content, provenance = Provenance(BeliefSource.INFERRED))
        setTags(row.id, tagsOf(memoryDAO.getMemoryById(row.id)?.tags) + INSIGHT_TAG)
        attachEntities(row.id, assistantId, listOf(name))
        return row
    }

    /** The entities linked to one memory (detail sheet chips). */
    suspend fun entitiesForMemory(memoryId: Int): List<MemoryEntityRow> =
        memoryDAO.entitiesForMemory(memoryId)

    /** Entity ids linked to a memory (captured before delete for undo). */
    suspend fun entityIdsForMemory(memoryId: Int): List<Long> =
        memoryDAO.entityIdsForMemory(memoryId)

    /** M4 - the owner says every memory of this name is one person: recall and summaries use it again. */
    suspend fun confirmSamePerson(entity: MemoryEntityRow) =
        memoryDAO.setEntityType(entity.id, me.rerere.rikkahub.data.ai.memory.asOnePerson(entity.type))

    /**
     * M4 - the owner splits [memoryIds] off [entity] as another person of the same name: a new entity
     * keyed "kamran#2" ("Kamran (2)") takes their links. Memories are untouched. Null when nothing
     * would move or everything would (that is a rename, not a split).
     */
    suspend fun splitEntity(entity: MemoryEntityRow, memoryIds: List<Int>): MemoryEntityRow? = inWriteTransaction {
        val linked = memoryDAO.memoriesForEntity(entity.id).map { it.id }.toSet()
        val moving = memoryIds.filter { it in linked }.distinct()
        if (moving.isEmpty() || moving.size == linked.size) return@inWriteTransaction null
        val taken = memoryDAO.entitiesOfAssistant(entity.assistantId).mapTo(HashSet()) { it.normalizedName }
        val (key, name) = me.rerere.rikkahub.data.ai.memory.splitName(entity.normalizedName, entity.name, taken)
        val now = System.currentTimeMillis()
        val id = memoryDAO.insertEntity(
            MemoryEntityRow(
                assistantId = entity.assistantId,
                name = name,
                normalizedName = key,
                type = me.rerere.rikkahub.data.ai.memory.ONE_PERSON_TYPE,
                createdAt = now,
                updatedAt = now,
            ),
        )
        moving.forEach { memoryId ->
            memoryDAO.deleteEntityLink(memoryId, entity.id)
            memoryDAO.insertEntityLink(MemoryEntityLinkEntity(memoryId = memoryId, entityId = id))
        }
        // What is left is one person now too.
        memoryDAO.setEntityType(entity.id, me.rerere.rikkahub.data.ai.memory.asOnePerson(entity.type))
        memoryDAO.entitiesOfAssistant(entity.assistantId).firstOrNull { it.id == id }
    }

    /** M4 - the owner merges [remove] into [keep] (the same person under two entries): its links move, it goes. */
    suspend fun mergeEntities(keep: MemoryEntityRow, remove: MemoryEntityRow) = inWriteTransaction {
        if (keep.id == remove.id || keep.assistantId != remove.assistantId) return@inWriteTransaction
        memoryDAO.reassignEntityLinks(remove.id, keep.id)
        // A memory linked to both keeps its one link to [keep]; the duplicate the move skipped goes.
        memoryDAO.deleteEntityLinks(remove.id)
        memoryDAO.deleteEntity(remove.id)
    }

    /** Memories linked to one entity (entity browsing). */
    suspend fun memoriesForEntity(entityId: Long): List<AssistantMemory> =
        memoryDAO.memoriesForEntity(entityId).map { it.toAssistantMemory() }

    /** Backlog - People & things: the assistant's tracked entities, for the browser. */
    suspend fun entitiesOfAssistant(assistantId: String): List<MemoryEntityRow> =
        memoryDAO.entitiesOfAssistant(assistantId)

    /**
     * Memory SOTA program - undo a delete: re-insert the captured row under [assistantId]
     * and move its revision trail (including the delete revision) to the new id, so the
     * history stays continuous.
     */
    suspend fun restoreDeleted(
        assistantId: String,
        memory: AssistantMemory,
        entityIds: List<Long> = emptyList(),
    ): AssistantMemory =
        writeMutex.withLock {
            val now = System.currentTimeMillis()
            // A restored profile row keeps its own cap and whole sentences, like any profile write.
            val content = cappedContentFor(assistantId, memory.content)
            val id = memoryDAO.insertMemory(
                MemoryEntity(
                    assistantId = assistantId,
                    content = content,
                    createdAt = memory.createdAt ?: now,
                    updatedAt = memory.updatedAt ?: now,
                    sourceConversationId = memory.sourceConversationId,
                    pinned = memory.pinned,
                    usedCount = memory.usedCount,
                    // The "last used X ago" surface used to
                    // reset on undo (lastUsedAt was the one field not copied back).
                    lastUsedAt = memory.lastUsedAt,
                    tags = memory.tags,
                    reviewedAt = memory.reviewedAt,
                )
            ).toInt()
            memoryDAO.reassignRevisions(memory.id, id)
            // Memory plan 1.4 - its belief, evidence and idea were kept on the dead id: they follow.
            // Never from a live row (an id that still exists is not the one deleted).
            beliefWrite("restore #${memory.id} as #$id") { ledger ->
                if (memoryDAO.getMemoryById(memory.id) == null) ledger.reassign(memory.id, id)
            }
            // Re-attach the entity links captured at delete time: the delete
            // dropped them and the nightly prune eats link-less entity rows. Per-link
            // runCatching: an entity pruned in the meantime must not fail the whole undo.
            entityIds.forEach { entityId ->
                runCatching {
                    memoryDAO.insertEntityLink(MemoryEntityLinkEntity(memoryId = id, entityId = entityId))
                }.onFailure { Log.w(TAG, "undo link re-attach failed (entity $entityId)", it) }
            }
            embeddingService?.enqueue(id, content)
            if (!assistantId.startsWith(PROFILE_SCOPE_PREFIX)) {
                copyWrite("profile after restoring #$id") { undoForgetLocked(assistantId, original = memory.id, restored = id, content = content) }
            }
            memory.copy(id = id, content = content)
        }

    /**
     * Memory SOTA program - possible contradictions the automatic path missed: embedded
     * pairs in the suspect band that also share content tokens ("older" = first created).
     * Pure analysis (no LLM); the UI offers keep-newer / keep-older / keep-both, and both
     * resolution paths preserve the losing text in the survivor's revision trail.
     */
    suspend fun findSuspectedConflicts(assistantId: String): List<SuspectedConflict>? =
        withContext(computeDispatcher) {
            // Null = the scan could not RUN (no embedding service/model);
            // callers must not render that as "no conflicts".
            val service = embeddingService ?: return@withContext null
            val currentModelId = service.currentModelId() ?: return@withContext null
            val rows = memoryDAO.getMemoriesOfAssistant(assistantId)
            val vectorRows = rows.mapNotNull { row ->
                row.embedding
                    ?.takeIf { row.embeddingModel == currentModelId }
                    ?.let { runCatching { decodeFloats(it) }.getOrNull() }
                    ?.let { vector -> row to vector }
            }
            suspectedConflictPairs(
                rows = vectorRows,
                minSimilarity = CONFLICT_SIMILARITY_MIN,
                minTokenOverlap = CONFLICT_TOKEN_OVERLAP_MIN,
                limit = CONFLICT_PAIR_LIMIT,
                mergeThreshold = mergeThresholdFor(currentModelId),
                knownNames = poolEntityNames(assistantId),
            ).map { (a, b, similarity) ->
                val (older, newer) = if ((a.createdAt ?: 0L) <= (b.createdAt ?: 0L)) a to b else b to a
                SuspectedConflict(
                    older = older.toAssistantMemory(),
                    newer = newer.toAssistantMemory(),
                    similarity = similarity,
                )
            }
        }
}

/** Memory SOTA program - one recent truth transition for a memory row (recall "previous"). */
data class Supersession(
    val previousContent: String,
    val validTo: Long,
    val reason: String,
)

/** Memory SOTA program - a possible contradiction between two live memories. */
data class SuspectedConflict(
    val older: AssistantMemory,
    val newer: AssistantMemory,
    val similarity: Double,
)

/**
 * Memory SOTA program - pure pairing for [MemoryRepository.findSuspectedConflicts]: rows in
 * the suspect band whose token overlap shows they are about the same thing (so "lives in
 * Baku" / "lives in Berlin" flag, while cosine-close strangers do not).
 */
internal suspend fun suspectedConflictPairs(
    rows: List<Pair<MemoryEntity, FloatArray>>,
    minSimilarity: Double,
    minTokenOverlap: Double,
    limit: Int,
    /** Per-model band upper bound (default keeps the historical constant). */
    mergeThreshold: Double = MemoryRepository.MERGE_SIMILARITY_THRESHOLD,
    /** Entity names of the pool, for the anchor guard ([memoryAnchorsOf]). */
    knownNames: Collection<String> = emptyList(),
): List<Triple<MemoryEntity, MemoryEntity, Double>> {
    val out = ArrayList<Triple<MemoryEntity, MemoryEntity, Double>>()
    // Computed only for pairs above the merge threshold that share a subject.
    val anchorsAt = HashMap<Int, MemoryAnchors>()
    fun anchorsOf(index: Int) = anchorsAt.getOrPut(index) { memoryAnchorsOf(rows[index].first.content, knownNames) }
    for (i in rows.indices) {
        // Cooperative checkpoint (parity with
        // consolidateDuplicates): the O(n^2) scan must stay cancellable on large stores.
        if (i % 64 == 0) kotlinx.coroutines.yield()
        for (j in i + 1 until rows.size) {
            val (a, vectorA) = rows[i]
            val (b, vectorB) = rows[j]
            val similarity = cosineSimilarity(vectorA, vectorB)
            if (similarity < minSimilarity) continue
            // at/above the merge threshold is NOT "handled
            // elsewhere". consolidateDuplicates also requires memoryContentsShareSubject, so a
            // one-token substitution ("lives in Baku" / "lives in Berlin", ~0.98) is REFUSED by
            // the merge - and the scan used to skip it for being above the threshold, so the
            // strongest contradictions were neither merged nor reported. Above the threshold a
            // pair is a conflict only when the subject guard or the anchor guard (a different
            // date, number, name or negation: "dentist March 3" / "dentist March 5") is what
            // stopped the merge.
            if (similarity >= mergeThreshold && memoryContentsShareSubject(a.content, b.content) &&
                !anchorsConflict(anchorsOf(i), anchorsOf(j))
            ) continue
            if (tokenOverlap(a.content, b.content) < minTokenOverlap) continue
            out += Triple(a, b, similarity)
        }
    }
    return out.sortedByDescending { it.third }.take(limit)
}

/** Shared-token fraction of the smaller side, over lowercased alnum tokens (>= 3 chars). */
internal fun tokenOverlap(a: String, b: String): Double {
    val tokensA = memoryTokens(a)
    val tokensB = memoryTokens(b)
    if (tokensA.isEmpty() || tokensB.isEmpty()) return 0.0
    val shared = tokensA.count { it in tokensB }
    return shared.toDouble() / minOf(tokensA.size, tokensB.size)
}

internal fun memoryTokens(text: String): Set<String> {
    val lowered = foldForMatch(text)
    val base = lowered
        .split(Regex("[^\\p{L}\\p{N}]+"))
        .filter { it.length >= 3 }
    // CJK runs collapse to one token above; bigrams restore word-ish
    // matching for scripts without spaces (recall, conflicts and MMR all consume this).
    return (base + cjkBigrams(lowered)).toSet()
}

/**
 * subject/attribute anchor for the "shorter paraphrase carries new
 * information" merge. Pure novelty (>= 2 unseen tokens) was too weak: an embedding-similar
 * memory about a DIFFERENT subject could be blended into the stored row, producing a compound
 * fact nobody said (e.g. "dog is brown" + "brother Ali lives in Baku" -> one row). Appending
 * requires the candidate to share at least one anchor token with the existing memory: the
 * first two content tokens (the sentence's subject/object slot) or, for terse facts, any
 * distinctive token when the stored row yields fewer than two.
 */
internal fun sharesMergeAnchor(existing: String, candidate: String): Boolean {
    val known = memoryTokens(existing)
    if (known.isEmpty()) return true
    val candidateTokens = memoryTokens(candidate)
    if (candidateTokens.isEmpty()) return false
    // Distinctive (>= 4 chars, CJK bigrams are 2 chars) tokens only: short generic openers
    // ("user", "the", "has") must not become a subject anchor, or a different-subject row
    // sharing only boilerplate would still absorb the candidate.
    val anchors = known.filter { it.length >= 4 }.toSet().ifEmpty { known.take(2).toSet() }
    return anchors.any { it in candidateTokens }
}

/**
 * The whitespace/letter split treats a CJK run as one "word", so 苹果 never
 * matched 我喜欢吃苹果 and the lexical arm, conflict detection and MMR were dead for CJK.
 * Runs of CJK code points additionally emit their character bigrams.
 */
private val CJK_RUN_REGEX = Regex("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}]+")

internal fun cjkBigrams(text: String): List<String> =
    CJK_RUN_REGEX.findAll(text).flatMap { match ->
        val run = match.value
        if (run.length < 2) emptyList() else (0 until run.length - 1).map { run.substring(it, it + 2) }
    }.toList()

/** Memory SOTA program - one ranked row with the signals the ranking preserved. */
internal data class RankedMemory(
    val entity: MemoryEntity,
    val score: Double,
    val similarity: Double,
    val lexicalHits: Int,
    /** Similarity against the optional secondary (previous-message) arm. */
    val secondarySimilarity: Double = 0.0,
)

/**
 * Memory SOTA program - fused ranking: vector/lexical/secondary arms reciprocally fused
 * (RRF, k=60), with usage as a modifier and recency as a bounded additive term:
 *
 *   score = fused * (0.85 + 0.15 * usage) + recency * 0.15
 *
 * An absent arm simply contributes nothing (an un-embedded row can rank on lexical hits
 * alone); rows with no arm signal at all score on usage+recency and fill the remaining
 * slots deterministically, stably ordered. [query] enables the lexical arm - a null query
 * keeps the pure-vector behavior legacy callers expect.
 */
internal fun rankMemoryEntitiesFull(
    entities: List<MemoryEntity>,
    queryVector: FloatArray,
    limit: Int,
    currentModelId: String? = null,
    query: String? = null,
    /** Optional second query vector (the previous user message). */
    secondaryVector: FloatArray? = null,
    /** Linked-entity names per memory id, joined into the lexical words. */
    entityNamesByMemoryId: Map<Int, List<String>> = emptyMap(),
    /** Phase 4 - memory types the question is after; a matching row's relevance gets x1.15. */
    intentKinds: Set<String> = emptySet(),
): List<RankedMemory> {
    if (entities.isEmpty() || limit <= 0) return emptyList()
    val now = System.currentTimeMillis()

    // Decode each blob ONCE into a shared map: the follow-up arm
    // used to re-decode every byte the vector arm had decoded moments earlier (2x
    // transient churn over the whole scope, per turn).
    val decodedById = HashMap<Int, FloatArray>(entities.size)
    entities.forEach { entity ->
        entity.embedding
            ?.takeIf { currentModelId == null || entity.embeddingModel == currentModelId }
            ?.let { runCatching { decodeFloats(it) }.getOrNull() }
            ?.let { decodedById[entity.id] = it }
    }
    // Vector arm: same-model aligned blobs only; a length mismatch is a foreign key into
    // the same space and counts as un-embedded (logged once per call).
    var dimMismatches = 0
    val similarityById = HashMap<Int, Double>(entities.size)
    entities.forEach { entity ->
        val vector = decodedById[entity.id]
        if (vector != null && vector.size != queryVector.size) {
            dimMismatches++
        } else if (vector != null) {
            val similarity = cosineSimilarity(queryVector, vector)
            if (similarity > 0.0) similarityById[entity.id] = similarity
        }
    }
    val vectorRankById = similarityById.entries
        .sortedByDescending { it.value }
        .mapIndexed { index, entry -> entry.key to index }
        .toMap()

    // Lexical arm: distinct query tokens (>= 2 chars) counted per row; ties by recency.
    val lexicalHitsById = HashMap<Int, Int>()
    val lexicalRankById: Map<Int, Int> = if (query.isNullOrBlank()) {
        emptyMap()
    } else {
        // Memory SOTA program - the lexical arm matches tags as well as content, by word
        // (a token like "is"/"to" inside "chair"/"Tokyo" used to count), ranked by BM25.
        val scores = memoryLexicalScores(entities, memoryQueryTokens(query), entityNamesByMemoryId)
        scores.forEach { (id, score) -> lexicalHitsById[id] = score.first }
        entities.filter { it.id in scores }
            .sortedWith(
                compareByDescending<MemoryEntity> { scores.getValue(it.id).second }
                    .thenByDescending { it.updatedAt ?: it.createdAt ?: 0L },
            )
            .mapIndexed { index, entity -> entity.id to index }
            .toMap()
    }

    // Follow-up arm: the PREVIOUS user message ranks on its own vector and
    // joins the same RRF sum at equal weight, so a follow-up turn is anchored by both
    // messages instead of one blended vector biased toward the older topic.
    val secondarySimilarityById = HashMap<Int, Double>()
    val secondaryRankById: Map<Int, Int> = if (secondaryVector == null) {
        emptyMap()
    } else {
        entities.mapNotNull { entity ->
            // Reuse the shared decode (model filter already applied).
            val vector = decodedById[entity.id]
                ?.takeIf { it.size == secondaryVector.size }
                ?: return@mapNotNull null
            val similarity = cosineSimilarity(secondaryVector, vector)
            if (similarity > 0.0) {
                secondarySimilarityById[entity.id] = similarity
                entity.id to similarity
            } else {
                null
            }
        }.sortedByDescending { it.second }
            .mapIndexed { index, entry -> entry.first to index }
            .toMap()
    }

    // Reciprocal rank fusion across whichever arms fired.
    val rrfK = 60.0
    val fusedById = HashMap<Int, Double>(entities.size)
    vectorRankById.forEach { (id, rank) -> fusedById[id] = (fusedById[id] ?: 0.0) + 1.0 / (rrfK + rank) }
    lexicalRankById.forEach { (id, rank) -> fusedById[id] = (fusedById[id] ?: 0.0) + 1.0 / (rrfK + rank) }
    secondaryRankById.forEach { (id, rank) -> fusedById[id] = (fusedById[id] ?: 0.0) + 1.0 / (rrfK + rank) }
    val maxFused = fusedById.values.maxOrNull() ?: 0.0

    return entities
        .map { entity ->
            val fused = fusedById[entity.id] ?: 0.0
            val fusedNorm = if (maxFused > 0.0) fused / maxFused else 0.0
            val kindFactor = if (intentKinds.isNotEmpty() && memoryKindOf(entity.tags) in intentKinds) 1.15 else 1.0
            RankedMemory(
                entity = entity,
                // Usage is a MODIFIER on relevance, not an additive term: the
                // old additive 0.15 let heavily-served noise outrank clearly-more-relevant
                // rows (served-by-fallback reinforced itself every turn). Recency stays
                // additive (bounded, decaying, cannot compound with itself).
                score = fusedNorm * kindFactor * me.rerere.rikkahub.data.ai.memory.importanceFactor(entity.tags) *
                    (0.85 + 0.15 * usageBoost(entity.usedCount)) +
                    recencyWeight(entity, now) * 0.15,
                similarity = similarityById[entity.id] ?: 0.0,
                lexicalHits = lexicalHitsById[entity.id] ?: 0,
                secondarySimilarity = secondarySimilarityById[entity.id] ?: 0.0,
            )
        }
        .sortedByDescending { it.score }
        .take(limit)
        .also {
            if (dimMismatches > 0) {
                Log.w(TAG, "rankMemoryEntities: $dimMismatches vectors had a length != ${queryVector.size}; treated as un-embedded")
            }
        }
}

/**
 * Collects, while one extraction batch runs in its context, the revision each row's first rewrite
 * wrote (applyMemoryOps). A revision found by time could be another writer's, and Undo on the
 * receipt would roll that one back.
 */
internal class RevisionRecorder : kotlin.coroutines.AbstractCoroutineContextElement(RevisionRecorder) {
    val firstByMemory = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    companion object Key : kotlin.coroutines.CoroutineContext.Key<RevisionRecorder>
}

/**
 * Query tokens for the lexical arms: length>=2, minus function words (English, Russian,
 * Azerbaijani, Turkish). Extraction
 * mandates "User prefers ..." phrasing, so "user" is one of them. With only seven stopwords,
 * "what is my sister's job" counted "what", "is" and "my" as hits, and any row saying "my" or
 * "is" passed the two-hit floor bypass.
 */
internal val MEMORY_LEXICAL_STOPWORDS: Set<String> = setOf(
    "user",
    "a", "about", "above", "after", "again", "against", "all", "also", "am", "an", "and", "any",
    "are", "as", "at", "be", "because", "been", "before", "being", "below", "between", "both",
    "but", "by", "can", "could", "did", "do", "does", "doing", "don", "done", "down", "during",
    "each", "else", "ever", "few", "for", "from", "further", "get", "got", "had", "has", "have",
    "having", "he", "her", "here", "hers", "herself", "him", "himself", "his", "how", "however",
    "if", "in", "into", "is", "isn", "it", "its", "itself", "just", "ll", "me", "might", "more",
    "most", "much", "must", "my", "myself", "no", "nor", "not", "now", "of", "off", "on", "once",
    "only", "or", "other", "ought", "our", "ours", "ourselves", "out", "over", "own", "same",
    "shall", "she", "should", "so", "some", "such", "than", "that", "the", "their", "theirs",
    "them", "themselves", "then", "there", "these", "they", "this", "those", "through", "to",
    "too", "under", "until", "up", "upon", "us", "ve", "very", "was", "wasn", "we", "were",
    "what", "whatever", "when", "where", "whether", "which", "while", "who", "whom", "whose",
    "why", "will", "with", "within", "without", "would", "yet", "you", "your", "yours",
    "yourself", "yourselves", "re", "tell", "know", "please", "remember", "recall",
    // A user may write Russian, Azerbaijani and Turkish too: their function words met the two-hit floor
    // just as "what" and "is" did ("что ты знаешь про ..."). Folded forms (foldForMatch): ё -> е,
    // ə -> e, ı -> i, accents dropped. "ve" is in the English list already. Turkish "ben" (I) and
    // "şu" (that) stay out: "Ben" is a name and "su" is water, and a query of only stopwords finds nothing.
    "что", "это", "как", "про", "для", "на", "не", "по", "из", "от", "до", "за", "мне", "меня",
    "мои", "моя", "мое", "ты", "он", "она", "мы", "вы", "они", "так", "уже", "еще", "или", "но",
    "же", "бы", "ли", "то", "там", "тут", "где", "когда", "кто", "его", "ее", "их", "был", "была",
    "было", "есть", "все", "знаешь", "помнишь",
    "bu", "da", "de", "ki", "mi", "mu", "ne", "bir", "ile", "ucun", "men", "sen", "biz", "siz",
    "onlar", "onun", "menim", "senin", "haqqinda", "barede", "nece", "niye", "hara", "harada",
    "nedir", "bilirsen", "xatirlayirsan",
    "icin", "ama", "cok", "daha", "gibi", "nasil", "hakkinda", "biliyor", "musun",
)

/**
 * BM25 lexical scores for [tokens] over [entities] (k1 = 1.2, b = 0.75; a word counts once
 * per row). A word most rows share ("lives", "likes") now weighs little and a rare one
 * ("penicillin", a name) a lot; the raw hit count weighed them the same. Value: hits to score.
 */
internal fun memoryLexicalScores(
    entities: List<MemoryEntity>,
    tokens: List<String>,
    entityNamesByMemoryId: Map<Int, List<String>>,
): Map<Int, Pair<Int, Double>> {
    if (entities.isEmpty() || tokens.isEmpty()) return emptyMap()
    val wordsById = entities.associate { it.id to memoryCandidateWords(it, entityNamesByMemoryId[it.id]) }
    val avgLength = (wordsById.values.sumOf { it.size }.toDouble() / wordsById.size).coerceAtLeast(1.0)
    val rows = wordsById.size.toDouble()
    val idf = tokens.associateWith { token ->
        val df = wordsById.values.count { tokenHits(token, it) }
        kotlin.math.ln(1.0 + (rows - df + 0.5) / (df + 0.5))
    }
    val k1 = 1.2
    val b = 0.75
    val scores = HashMap<Int, Pair<Int, Double>>()
    wordsById.forEach { (id, words) ->
        val hit = tokens.filter { tokenHits(it, words) }
        if (hit.isEmpty()) return@forEach
        val lengthNorm = 1.0 - b + b * words.size / avgLength
        scores[id] = hit.size to hit.sumOf { idf.getValue(it) * (k1 + 1) / (1.0 + k1 * lengthNorm) }
    }
    return scores
}

/** The shortest word the ending-tolerant match takes as a stem, and the longest ending it allows. */
private const val STEM_MIN_CHARS = 4
private const val ENDING_MAX_CHARS = 4

/**
 * Whether query token [token] matches stored word [word]: equal, or one is the other plus a short
 * ending of letters ("şəbnəmin" / "şəbnəm", "bakıda" / "bakı", "кириллу" / "кирилл", "lives" /
 * "live"). Azerbaijani and Russian mark case with endings, so exact words missed most mentions of
 * a name or a place. Both sides come folded ([foldForMatch]).
 */
internal fun tokenMatchesWord(token: String, word: String): Boolean {
    if (token == word) return true
    val (stem, longer) = if (token.length < word.length) token to word else word to token
    return stem.length >= STEM_MIN_CHARS &&
        longer.length - stem.length <= ENDING_MAX_CHARS &&
        longer.startsWith(stem) &&
        longer.substring(stem.length).all { it.isLetter() }
}

internal fun tokenHits(token: String, words: Set<String>): Boolean =
    token in words || (token.length >= STEM_MIN_CHARS && words.any { tokenMatchesWord(token, it) })

internal fun memoryQueryTokens(query: String): List<String> {
    val lowered = foldForMatch(query)
    val base = lowered
        .split(Regex("[^\\p{L}\\p{N}]+"))
        .filter { it.length >= 2 && it !in MEMORY_LEXICAL_STOPWORDS }
    // See memoryTokens.
    return (base + cjkBigrams(lowered)).distinct()
}

/** Content + tags + linked-entity names, the full matcher input. */
internal fun memoryCandidateWords(entity: MemoryEntity, entityNames: List<String>?): Set<String> {
    // Only the owner's tags: matching "kind:person" or "archived" as words pulled up every row
    // of that kind (or the whole archive) for any message saying "person" or "archived". The kind
    // still steers recall through the query's intent kinds.
    val ownTags = me.rerere.rikkahub.data.ai.memory.userTags(entity.tags).joinToString(" ")
    val extras = listOfNotNull(ownTags, entityNames?.joinToString(" "))
        .filter { it.isNotBlank() }
        .joinToString(" ")
    return memoryLexicalWords(entity.content, extras)
}

/**
 * Entity names additionally lose surrounding punctuation and collapse inner
 * runs to single spaces, so "Sarah", "sarah!" and "Sarah," key to one entity row.
 * (Grandfathered rows keep their old normalized_name until a reconcile sweep runs -
 * noted as a follow-up.)
 */
internal fun normalizeEntityName(name: String): String =
    java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFC)
        .lowercase()
        // "İ".lowercase() is "i" plus a combining dot above (U+0307): without this "İlqar" keyed as
        // "i lqar" and never met "ilqar". Other combining marks stay part of the letter they follow.
        .replace("\u0307", "")
        .replace(Regex("[^\\p{L}\\p{M}\\p{N}]+"), " ")
        .trim()

/** F10 - one change to bring an entity row's stored key in line with [normalizeEntityName]. */
internal sealed class EntityRekey {
    data class Rename(val id: Long, val key: String) : EntityRekey()
    /** Two rows now share a key: [from]'s links move to [into] and [from] goes. Memories are untouched. */
    data class Merge(val from: Long, val into: Long) : EntityRekey()
}

/**
 * Rows whose stored key predates the current [normalizeEntityName] (Azerbaijani "İ", decomposed
 * letters): renamed in place, or merged into the row that already holds the right key in the
 * same scope. Pure, so the maintenance pass can be tested without a database.
 */
internal fun planEntityRekeys(rows: List<MemoryEntityRow>): List<EntityRekey> {
    val plan = mutableListOf<EntityRekey>()
    rows.groupBy { it.assistantId }.forEach { (_, scope) ->
        val holder = HashMap<String, Long>()
        // Rows already keyed right claim their key first; the rest follow by id.
        val ordered = scope.sortedWith(compareBy({ it.normalizedName != normalizeEntityName(it.name) }, { it.id }))
        ordered.forEach { row ->
            val key = normalizeEntityName(row.name)
            val keeper = holder[key]
            when {
                keeper != null -> plan += EntityRekey.Merge(from = row.id, into = keeper)
                key != row.normalizedName -> {
                    plan += EntityRekey.Rename(row.id, key)
                    holder[key] = row.id
                }
                else -> holder[key] = row.id
            }
        }
    }
    return plan
}

/** Applies [planEntityRekeys] to the stored entities; returns how many rows changed. */
internal suspend fun rekeyEntities(dao: MemoryDAO): Int {
    val plan = planEntityRekeys(dao.allEntities())
    plan.forEach { change ->
        when (change) {
            is EntityRekey.Rename -> dao.setEntityNormalized(change.id, change.key)
            is EntityRekey.Merge -> {
                dao.reassignEntityLinks(change.from, change.into)
                dao.deleteEntityLinks(change.from)
                dao.deleteEntity(change.from)
            }
        }
    }
    return plan.size
}

/**
 * The single lexical matcher: lowercase word set over content + tags, split on
 * non-alphanumerics. Used by both the fused lexical arm and the no-embedding fallback so a
 * fix to one can never drift from the other.
 */
internal fun memoryLexicalWords(content: String, tags: String?): Set<String> {
    val text = foldForMatch(content + " " + (tags ?: ""))
    val base = text
        .split(Regex("[^\\p{L}\\p{N}]+"))
        .filter { it.isNotEmpty() }
    // See memoryTokens: CJK bigrams ride alongside the whole runs.
    return (base + cjkBigrams(text)).toHashSet()
}

/**
 * L06-1 - overlap between two memory texts for the merge safety net: shared tokens over the
 * smaller token set (stopword-filtered like the recall arms), requiring at least two shared
 * tokens so a single common word cannot trigger a merge. 1.0 = the smaller text's tokens are
 * all contained in the other. Threshold: [MERGE_LEXICAL_THRESHOLD].
 */
internal fun memoryLexicalOverlap(a: String, b: String): Double {
    val wordsA = memoryQueryTokens(a).toSet()
    val wordsB = memoryQueryTokens(b).toSet()
    if (wordsA.isEmpty() || wordsB.isEmpty()) return 0.0
    val shared = wordsA.count { it in wordsB }
    if (shared < 2) return 0.0
    return shared.toDouble() / minOf(wordsA.size, wordsB.size)
}

/** L06-1 - the merge safety net's threshold for rows the cosine arm cannot see. */
internal const val MERGE_LEXICAL_THRESHOLD = 0.85

/** Reinforcement: 0 until first use, then asymptotic to 1 (~20 serves is full weight). */
/** The no-signal recency fallback and its RECENT arm signals. */
private fun noSignalFallback(
    rest: List<MemoryEntity>,
    limit: Int,
): Pair<List<MemoryEntity>, Map<Int, RecallSignal>> {
    // No way to rank by meaning (no gateway, nothing embedded) AND no lexical signal: the
    // newest rows stand in rather than nothing, bounded by NO_SIGNAL_FALLBACK_LIMIT. They are
    // marked as stand-ins, so the turn does not stamp them as used.
    val rows = rest.sortedByDescending { it.updatedAt ?: it.createdAt ?: 0L }
        .take(minOf(limit, MemoryRepository.NO_SIGNAL_FALLBACK_LIMIT))
    return rows to rows.associate { it.id to RecallSignal(RecallArm.RECENT, ScoreBucket.NONE, STAND_IN_DETAIL) }
}

internal fun usageBoost(usedCount: Int): Double =
    if (usedCount <= 0) 0.0 else (kotlin.math.ln(1.0 + usedCount) / kotlin.math.ln(21.0)).coerceAtMost(1.0)

/**
 * Trivial-turn guard: greetings and acks ("ok", "thanks!", "yes do it")
 * can neither be embedded usefully nor match memories, so the recall fetch (embedding
 * call + full-scope ranking) is skipped for them. A question mark, question word, digit,
 * '@', capitalised token or 4+ tokens reads as a real signal and keeps recall on.
 */
/** CJK codepoint test (Unified + Ext-A + kana + hangul). */
private fun Char.isCjk(): Boolean =
    code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF ||
        code in 0x3040..0x30FF || code in 0xAC00..0xD7AF

/** Short CJK greetings/acks the trivial guard may still skip. */
private val CJK_TRIVIAL_GREETINGS = listOf(
    "你好", "您好", "嗨", "哈喽", "在吗",
    "谢谢", "谢了", "多谢", "好的", "好嘞",
    "收到", "嗯", "哈哈", "呵呵", "晩安",
    "早安", "早上好", "晚上好", "行", "可以",
    "对", "是",
)

/**
 * The words that carry no retrievable content on their own. A turn is
 * trivial only when EVERY word is here; anything else runs recall.
 */
private val ASCII_TRIVIAL_WORDS = setOf(
    "ok", "okay", "k", "kk", "fine", "sure", "yes", "yep", "yeah", "ya", "no", "nope",
    "thanks", "thank", "you", "thx", "ty", "np", "please", "pls",
    "nice", "cool", "great", "good", "perfect", "awesome", "alright", "right",
    "continue", "go", "on", "do", "it", "i", "see", "got", "more", "again",
    "hm", "hmm", "lol", "haha", "hehe", "hey", "hi", "hello", "bye", "wait",
    // "thanks a lot", "thank you very much" - filler that carries no topic.
    "a", "lot", "very", "much",
)

/** The same acks in Azerbaijani and Russian ("sağ ol", "oldu", "yaxşı", "спасибо", "понял"). */
private val AZ_RU_TRIVIAL_WORDS = setOf(
    "sağ", "ol", "sağol", "çox", "təşəkkür", "təşəkkürlər", "oldu", "yaxşı", "hə", "bəli", "yox",
    "əla", "salam", "tamam", "aydındır", "davam", "et", "super",
    "спасибо", "большое", "ок", "окей", "да", "нет", "понял", "поняла", "понятно", "ясно",
    "хорошо", "ладно", "отлично", "супер", "класс", "привет", "пока", "ага", "угу", "давай", "продолжай",
)

/** Every trivial word, folded the way a turn's words are ([foldForMatch]). */
private val TRIVIAL_WORDS: Set<String> = (ASCII_TRIVIAL_WORDS + AZ_RU_TRIVIAL_WORDS).mapTo(HashSet()) { foldForMatch(it) }

internal fun isTrivialRecallQuery(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return true
    if (trimmed.length > 64) return false
    // The FULLWIDTH question mark counts too ("是吗？").
    if (trimmed.contains('?') || trimmed.contains('？')) return false
    if (trimmed.any { it.isDigit() } || trimmed.contains('@')) return false
    // CJK turns carry no spaces and no case, so every ASCII heuristic
    // below reads them as greetings ("今天天气怎么样" -> one token, no capital ->
    // trivial) and recall was silently skipped for real Chinese/Japanese/Korean
    // questions. Any CJK-bearing turn is content unless it IS (or opens with, <=8
    // chars) a known short greeting.
    if (trimmed.any { it.isCjk() }) {
        return CJK_TRIVIAL_GREETINGS.any { g ->
            trimmed == g || (g.length >= 2 && trimmed.length <= 8 && trimmed.startsWith(g))
        }
    }
    // Content-first, not shape-first. This used to treat anything
    // <=3 lowercase tokens as an ack, so "my sister", "peanut allergy", "sister birthday" and
    // "baku trip" skipped recall entirely while "in Baku" did not - the only difference was a
    // capital letter, and chat input is routinely lowercase. The retrieval eval's own golden
    // query ("my sister") sat on the wrong side of the guard it was measuring.
    if (trimmed.none { it.isLetterOrDigit() }) return true
    val words = foldForMatch(trimmed)
        .split(Regex("[^\\p{L}\\p{N}']+"))
        .filter { it.isNotBlank() }
    if (words.isEmpty()) return true
    return words.all { it in TRIVIAL_WORDS }
}

/**
 * Whether a known entity's name matches the query tokens: single-word
 * names match a token directly; multi-word names need all their words (>= 2 chars) present.
 * Names fold like the query ([foldForMatch]) and a word may carry a case ending ("Şəbnəmin").
 */
internal fun entityNameMatchesQuery(name: String, queryTokens: Set<String>): Boolean {
    val parts = foldForMatch(name).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }
    if (parts.isEmpty()) return false
    return parts.all { part -> part in queryTokens || queryTokens.any { tokenMatchesWord(it, part) } }
}

/**
 * Local entity candidates for tool-written memories (no LLM hop): tokens
 * that start with an uppercase letter and look like names/places/projects, minus common
 * sentence starters. Deduped, capped at [MAX_MEMORY_ENTITIES]-adjacent count.
 */
internal fun extractEntityCandidates(text: String): List<String> {
    val stoplist = setOf(
        "The", "This", "That", "These", "Those", "There", "Then", "Than", "They", "Their",
        "And", "But", "Also", "However", "Note", "User", "Memory", "It", "Its", "We", "You",
        "What", "When", "Where", "Who", "Why", "How", "If", "In", "On", "At", "For", "To",
    )
    // Any alphabet (Şəbnəm, İlqar, Кирилл), and a run of capitalised words stays one name
    // ("New York"). A run that opens a sentence loses its first word: "Called Кирилл" is Кирилл.
    return ENTITY_CANDIDATE.findAll(text)
        .flatMap { match ->
            val words = match.value.split(Regex("\\s+"))
            val opensSentence = match.range.first == 0 ||
                text.substring(0, match.range.first).trimEnd().lastOrNull()?.let { it in ".!?\n" } == true
            when {
                // A long run of capitals is a list of names ("Nigar Kamran Leyla"), not one name.
                words.size > MAX_NAME_WORDS -> words.asSequence()
                words.size > 1 && (opensSentence || words.first() in stoplist) -> sequenceOf(words.drop(1).joinToString(" "))
                else -> sequenceOf(match.value)
            }
        }
        .filter { it !in stoplist }
        .distinctBy { normalizeEntityName(it) }
        .take(6)
        .toList()
}

/** Compatibility view returning (entity, score) pairs. */
internal fun rankMemoryEntitiesScored(
    entities: List<MemoryEntity>,
    queryVector: FloatArray,
    limit: Int,
    currentModelId: String? = null,
): List<Pair<MemoryEntity, Double>> =
    rankMemoryEntitiesFull(entities, queryVector, limit, currentModelId).map { it.entity to it.score }

/** The historical entity-only view of [rankMemoryEntitiesFull]. */
internal fun rankMemoryEntities(
    entities: List<MemoryEntity>,
    queryVector: FloatArray,
    limit: Int,
    currentModelId: String? = null,
): List<MemoryEntity> =
    rankMemoryEntitiesFull(entities, queryVector, limit, currentModelId).map { it.entity }

internal fun recencyWeight(entity: MemoryEntity, now: Long): Double {
    val stamp = entity.updatedAt ?: entity.createdAt ?: return 0.0
    val ageDays = ((now - stamp).coerceAtLeast(0L)) / 86_400_000.0
    return 1.0 / (1.0 + ageDays)
}

/**
 * Memory round (v36) - lexical fallback ranking for recall when no embedding path is live:
 * BM25 over the distinct query tokens (see [memoryLexicalScores]); ties break by recency. Deliberately simple and deterministic - it exists so users without an
 * embedding model still get relevance-ordered recall instead of pure recency. Returns an
 * empty list when there are no usable tokens or nothing matches (callers decide the
 * something-is-better-than-nothing fallback).
 */
internal fun rankMemoryEntitiesLexical(
    entities: List<MemoryEntity>,
    query: String,
    limit: Int,
    entityNamesByMemoryId: Map<Int, List<String>> = emptyMap(),
): List<MemoryEntity> {
    if (entities.isEmpty() || limit <= 0) return emptyList()
    // Same matcher and BM25 scores as the fused arm (content, tags, entity names).
    val scores = memoryLexicalScores(entities, memoryQueryTokens(query), entityNamesByMemoryId)
    return entities
        .filter { it.id in scores }
        .sortedWith(
            compareByDescending<MemoryEntity> { scores.getValue(it.id).second }
                .thenByDescending { it.updatedAt ?: it.createdAt ?: 0L },
        )
        .take(limit)
}

/** At most this many capitalised words make one name ("New York City"). */
private const val MAX_NAME_WORDS = 3

/** A capitalised word in any script, optionally followed by more on the same line. */
private val ENTITY_CANDIDATE = Regex("[\\p{Lu}][\\p{L}\\p{M}\\p{N}]{2,}(?:[ \\t]+[\\p{Lu}][\\p{L}\\p{M}\\p{N}]{2,})*")

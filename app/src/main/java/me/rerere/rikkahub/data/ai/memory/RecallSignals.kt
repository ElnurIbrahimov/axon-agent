package me.rerere.rikkahub.data.ai.memory

/**
 * Recall observability: for every memory actually injected into a turn's
 * prompt, which arm matched it (vector similarity / keyword / earlier-message / entity
 * graph / pinned / recency fallback) and a coarse closeness bucket. The repository records
 * the tuples per recall; the loop persists them on the turn's RecalledMemory annotation
 * (compact "id:ARM:bucket:detail" codes) so the recall sheet can render honest chips and
 * the trace sheet can show the ranked detail without any schema change.
 */

enum class RecallArm { SIMILARITY, KEYWORD, EARLIER_MESSAGE, ENTITY, PINNED, RECENT }

enum class ScoreBucket { STRONG, CLOSE, WEAK, NONE }

data class RecallSignal(
    val arm: RecallArm,
    val bucket: ScoreBucket = ScoreBucket.NONE,
    val detail: String? = null,
)

/**
 * Detail on the rows recall serves as a stand-in when it cannot rank by meaning at all (no
 * embedding gateway, nothing embedded yet): the newest rows, matched to nothing.
 */
internal const val STAND_IN_DETAIL = "stand-in"

/**
 * The memories a turn stamps as used. A stand-in was shown, not matched: stamping it raised its
 * rank on the next turn and kept it from ever archiving, a loop that fed itself.
 */
internal fun memoryIdsToStamp(ids: Collection<Int>, signalOf: (Int) -> RecallSignal?): List<Int> =
    ids.filterNot { signalOf(it)?.detail == STAND_IN_DETAIL }

/**
 * In-memory transport between the repository (which ranks) and the loop (which persists).
 *
 * Keyed by CONVERSATION and bounded: the old singleton was one
 * process-global id-keyed map, so two chats generating at once could read each other's
 * signals (shared/global memories especially), and entries were never evicted.
 */
class RecallSignalCache {
    private val lock = Any()

    /**
     * Per conversation, each memory pool's signals from its latest recall. One turn can recall
     * several pools (an assistant's own and the shared one in a room, and every room member its
     * own): one map per conversation let the second recall wipe the first's signals.
     */
    private val signals = object : LinkedHashMap<String, MutableMap<String, Map<Int, RecallSignal>>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MutableMap<String, Map<Int, RecallSignal>>>): Boolean =
            size > MAX_CONVERSATIONS
    }
    @Volatile
    private var debugLines: List<String> = emptyList()

    /** [map] is [pool]'s recall for this conversation; it replaces that pool's last one only. */
    fun record(conversationKey: String, map: Map<Int, RecallSignal>, pool: String = DEFAULT_POOL) {
        synchronized(lock) { signals.getOrPut(conversationKey) { HashMap() }[pool] = map }
    }

    fun recordDebug(lines: List<String>) {
        debugLines = lines
    }

    /** [id]'s signal in this conversation, from whichever pool's recall served it (ids are unique across pools). */
    fun signalFor(conversationKey: String, id: Int): RecallSignal? =
        synchronized(lock) { signals[conversationKey]?.values?.firstNotNullOfOrNull { it[id] } }

    fun debugSnapshot(): List<String> = debugLines

    companion object {
        /** Bucket for callers without a conversation (single-chat flows keep working). */
        const val DEFAULT_KEY = "__conversation__"

        /** Pool for callers that do not name one. */
        const val DEFAULT_POOL = "__pool__"
        private const val MAX_CONVERSATIONS = 8
        val shared = RecallSignalCache()
    }
}

/** The served rows' closeness bucket (coarse and stable for chips). */
internal fun scoreBucketFor(similarity: Double, floor: Double = 0.33): ScoreBucket = when {
    similarity >= 0.5 -> ScoreBucket.STRONG
    similarity >= floor -> ScoreBucket.CLOSE
    similarity > 0.0 -> ScoreBucket.WEAK
    else -> ScoreBucket.NONE
}

/**
 * Which arm carried this row, given the fused per-row signals. Precedence
 * mirrors the pipeline: a floor-strength vector match wins; keywords catch lexical-only
 * rows; the follow-up message arm next; entity links explain otherwise signal-less rows;
 * the residual case is a weak keyword hit.
 */
internal fun rankRecallSignal(
    similarity: Double,
    lexicalHits: Int,
    secondarySimilarity: Double,
    entityNames: List<String>,
    floor: Double = 0.33,
): RecallSignal = when {
    similarity >= floor -> RecallSignal(RecallArm.SIMILARITY, scoreBucketFor(similarity, floor))
    lexicalHits > 0 -> RecallSignal(RecallArm.KEYWORD, scoreBucketFor(similarity, floor))
    secondarySimilarity >= floor ->
        RecallSignal(RecallArm.EARLIER_MESSAGE, scoreBucketFor(secondarySimilarity, floor))
    entityNames.isNotEmpty() ->
        RecallSignal(RecallArm.ENTITY, scoreBucketFor(similarity, floor), entityNames.first())
    else -> RecallSignal(RecallArm.KEYWORD, scoreBucketFor(similarity, floor))
}

/** Compact code for the persisted annotation ("id:ARM:bucket:detail"). */
internal fun encodeSignal(id: Int, signal: RecallSignal): String =
    "$id:${signal.arm.name}:${signal.bucket.name}:${signal.detail.orEmpty()}"

/** One decoded annotation entry. */
data class RecallSignalRecord(
    val id: Int,
    val arm: RecallArm,
    val bucket: ScoreBucket,
    val detail: String,
)

/** Decode persisted codes; malformed entries are dropped, never crash. */
internal fun decodeSignals(codes: List<String>): List<RecallSignalRecord> = codes.mapNotNull { code ->
    val parts = code.split(":", limit = 4)
    val id = parts.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
    val arm = parts.getOrNull(1)?.let { runCatching { RecallArm.valueOf(it) }.getOrNull() } ?: return@mapNotNull null
    val bucket = parts.getOrNull(2)?.let { runCatching { ScoreBucket.valueOf(it) }.getOrNull() } ?: ScoreBucket.NONE
    RecallSignalRecord(id, arm, bucket, parts.getOrNull(3).orEmpty())
}

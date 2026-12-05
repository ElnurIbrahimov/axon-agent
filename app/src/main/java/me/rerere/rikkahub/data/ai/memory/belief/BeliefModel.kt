package me.rerere.rikkahub.data.ai.memory.belief

/**
 * How Axon came to know a memory. Stored as [wire] in memory_belief.source_type.
 * Order of trust is set by [BeliefMath.conf0], not by this enum.
 */
enum class BeliefSource(val wire: String) {
    /** He said it in a chat (extraction). */
    SAID("said"),

    /** He typed or edited it himself (memory page, review, recall sheet). */
    OWNER("owner"),

    /** Advice Axon gave that he accepted. */
    ADVICE("advice"),

    /** Read from a tool result (a page, a file, a message the agent opened). */
    SEEN("seen"),

    /** Learned from what he did (regenerations, edits, follow-through). */
    DID("did"),

    /** Axon's own inference (journal page, insights). Never self-confirming. */
    INFERRED("inferred"),
    ;

    companion object {
        fun fromWire(wire: String?): BeliefSource? = entries.firstOrNull { it.wire == wire }
    }
}

/** How strongly he hedged when he said it ("maybe" vs "I think"). */
enum class HedgeStrength { WEAK, STRONG }

/** His hedge, kept verbatim in his language. */
data class Hedge(val words: String, val strength: HedgeStrength)

/** What a writer knows about where a new or changed memory came from. */
data class Provenance(
    val source: BeliefSource,
    /** His hedge words verbatim, when he hedged. */
    val hedge: String? = null,
    val conversationId: String? = null,
    /** Came through a compaction summary rather than his own message. */
    val viaCompaction: Boolean = false,
    /** memory_tool with his approval and `source:"said"`. */
    val toolSaid: Boolean = false,
    /** Best-effort language tag ("en", "ru", "az"). */
    val lang: String? = null,
    /**
     * The text was just replaced by his own words (a correction): the belief starts over from
     * this source, and evidence about the old text stops counting (neutral notes stay as history).
     */
    val reanchor: Boolean = false,
)

/** One piece of evidence for (+1) or against (-1) a belief; 0 = neutral note. */
data class EvidenceInput(
    val polarity: Int,
    /** One of [EvidenceChannel]. */
    val channel: String,
    /** Unique per memory: the same key never counts twice (see [EvidenceKeys]). */
    val independenceKey: String,
    val weight: Double,
    val conversationId: String? = null,
    val ref: String? = null,
    /** At most 200 characters. */
    val note: String? = null,
)

/** Evidence channels written to memory_evidence.channel. */
object EvidenceChannel {
    const val OWNER = "owner"
    const val SAID = "said"
    const val OBSERVED = "observed"
    const val RETEST = "retest"
    const val FORECAST = "forecast"
    const val DID = "did"
    const val CONTRADICTION = "contradiction"
}

/** Builders for independence keys, so every writer forms them the same way. */
object EvidenceKeys {
    fun said(conversationId: String) = "said:$conversationId"
    fun owner(day: String) = "owner:$day"
    fun observed(probe: String, record: String) = "$probe:$record"
    fun retest(day: String) = "retest:$day"
    fun forecast(forecastId: String) = "forecast:$forecastId"
    fun did(dimension: String, isoWeek: String) = "did:$dimension:$isoWeek"
    fun contradiction(conversationId: String) = "contradiction:$conversationId"
}

/** Evidence weights (log-odds), see the plan section 2. */
object EvidenceWeights {
    const val OWNER_CONFIRM = 1.5
    const val OBSERVED_FOR = 1.0
    const val OBSERVED_AGAINST = 1.2
    const val SAID_AGAIN = 0.7
    const val RETEST_PASS = 0.8
    const val RETEST_FAIL = 1.2
    const val FORECAST_HIT = 0.4
    const val FORECAST_MISS = 0.5
    const val CONTRADICTION = 1.2
}

/** A belief as readers see it: stored values, or [BeliefDefaults] for a row not backfilled yet. */
data class BeliefView(
    val memoryId: Int,
    val source: BeliefSource,
    val hedge: String?,
    val conf0: Double,
    val confidence: Double,
    val support: Int,
    val against: Int,
    val lastTestedAt: Long?,
    val nextTestAt: Long?,
    val labileUntil: Long?,
    val hyperStage: Int,
    val quiet: Boolean,
    val backfilled: Boolean,
    /** True when no memory_belief row exists yet (values are defaults). */
    val defaulted: Boolean = false,
) {
    fun isLabile(nowMs: Long): Boolean = (labileUntil ?: 0L) > nowMs
}

/** Confidence in words for the UI and the prompt. */
enum class ConfidenceWord { SURE, FAIRLY_SURE, UNSURE }

fun confidenceWord(confidence: Double): ConfidenceWord = when {
    confidence >= 0.80 -> ConfidenceWord.SURE
    confidence >= 0.55 -> ConfidenceWord.FAIRLY_SURE
    else -> ConfidenceWord.UNSURE
}

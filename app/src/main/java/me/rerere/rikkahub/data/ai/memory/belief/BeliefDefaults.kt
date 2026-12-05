package me.rerere.rikkahub.data.ai.memory.belief

import me.rerere.rikkahub.data.ai.memory.INSIGHT_TAG
import me.rerere.rikkahub.data.ai.memory.isFromAssistant
import me.rerere.rikkahub.data.ai.memory.tagList

/**
 * Plan 1.4 - the belief of a memory that has no memory_belief row yet (written before v63, or
 * not backfilled tonight), read from what the row already says about itself.
 */
object BeliefDefaults {

    const val INSIGHT = 0.50
    const val ADVICE = 0.70
    const val PINNED = 0.90
    const val REVIEWED = 0.85
    const val PLAIN = 0.70

    /** A hedge in the text caps the start, whatever the source. */
    const val WEAK_HEDGE_CAP = 0.55
    const val STRONG_HEDGE_CAP = 0.40

    /**
     * Nightly summary (kind:insight) -> inferred 0.50; accepted advice (source:assistant) ->
     * advice 0.70; pinned -> owner 0.90; kept in a review -> said 0.85; anything else -> said 0.70.
     */
    fun of(memoryId: Int, tags: String?, pinned: Boolean, reviewedAt: Long?, content: String): BeliefView {
        val (source, base) = when {
            INSIGHT_TAG in tagList(tags) -> BeliefSource.INFERRED to INSIGHT
            isFromAssistant(tags) -> BeliefSource.ADVICE to ADVICE
            pinned -> BeliefSource.OWNER to PINNED
            reviewedAt != null -> BeliefSource.SAID to REVIEWED
            else -> BeliefSource.SAID to PLAIN
        }
        val hedge = BeliefMath.hedgeOf(content)
        val conf0 = when (hedge?.strength) {
            null -> base
            HedgeStrength.WEAK -> minOf(base, WEAK_HEDGE_CAP)
            HedgeStrength.STRONG -> minOf(base, STRONG_HEDGE_CAP)
        }
        return BeliefView(
            memoryId = memoryId,
            source = source,
            hedge = hedge?.words,
            conf0 = conf0,
            confidence = conf0,
            support = 0,
            against = 0,
            lastTestedAt = null,
            nextTestAt = null,
            labileUntil = null,
            hyperStage = 0,
            quiet = false,
            backfilled = false,
            defaulted = true,
        )
    }
}

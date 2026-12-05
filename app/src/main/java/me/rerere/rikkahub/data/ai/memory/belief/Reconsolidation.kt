package me.rerere.rikkahub.data.ai.memory.belief

import android.util.Log
import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.data.ai.memory.MemoryOp
import me.rerere.rikkahub.data.ai.memory.anchorsCover
import me.rerere.rikkahub.data.ai.memory.memoryAnchorsOf
import me.rerere.rikkahub.data.repository.MemoryRepository

private const val TAG = "Reconsolidation"

/**
 * Who may rewrite a memory's text (plan section 2, "Reconsolidation"). A memory the agent used
 * and the owner then contradicted is open to correction; anything else keeps its words unless
 * the owner or a declared conflict changes them. Writers that may not rewrite can still add
 * evidence, set a row labile, mark it stale or queue a "Check this" card.
 */
object BeliefGate {
    enum class Writer {
        /** He typed or edited it himself. */
        OWNER,

        /** Extraction declared the old value no longer true ("reason":"conflict"). */
        EXTRACTION_CONFLICT,

        /** Extraction refined the text without declaring a conflict. */
        EXTRACTION_UPDATE,

        /** A nightly pass (staleness, insights, re-tests). */
        NIGHTLY,

        /** Axon's own inference (journal page, insights, self-model). */
        INFERRED,
    }

    /**
     * Whether [writer] may replace the text of a memory whose belief is [belief]. A plain extraction
     * update must keep every date, number and name the old text holds ([anchorsPreserved]), unless
     * a recent contradiction left the row labile.
     */
    fun mayRewrite(writer: Writer, belief: BeliefView?, anchorsPreserved: Boolean, nowMs: Long): Boolean =
        when (writer) {
            Writer.OWNER, Writer.EXTRACTION_CONFLICT -> true
            Writer.EXTRACTION_UPDATE -> anchorsPreserved || belief?.isLabile(nowMs) == true
            Writer.NIGHTLY, Writer.INFERRED -> false
        }
}

object Reconsolidation {
    /** A corrected row Axon was at least this sure of gets hypercorrection probes. */
    const val HYPER_MIN_CONFIDENCE = 0.75

    /** Evidence notes are at most this long (memory_evidence.note). */
    const val NOTE_MAX_CHARS = 200

    /** The correcting message kept as the probe's cue, at most this long. */
    const val CUE_MAX_CHARS = 1_000

    /** [newText] keeps every date, number and name of [oldText], with the same negation. */
    fun anchorsPreserved(oldText: String, newText: String): Boolean =
        anchorsCover(kept = memoryAnchorsOf(newText), dropped = memoryAnchorsOf(oldText))

    /**
     * A conflict on a row the previous reply used ([recalled]) while Axon was confident of it: the
     * high-confidence error people remember the correction of best, if they are tested on it again.
     */
    fun startsHypercorrection(writer: BeliefGate.Writer, recalled: Boolean, before: BeliefView?): Boolean =
        writer == BeliefGate.Writer.EXTRACTION_CONFLICT && recalled &&
            (before?.confidence ?: 0.0) >= HYPER_MIN_CONFIDENCE

    internal fun note(prefix: String, text: String?): String = (prefix + text.orEmpty()).take(NOTE_MAX_CHARS)
}

/**
 * One extraction update under the reconsolidation rules. False when [BeliefGate] held it back: the
 * old text stays, and a contradiction note keeps what was proposed. A conflict that corrects a row
 * the previous reply used ([recalledIds]) while Axon was sure of it adds contradiction evidence and
 * schedules hypercorrection probes cued by [ownerMessage]. A failed text write throws, as before.
 */
internal suspend fun reconsolidateUpdate(
    repo: MemoryRepository,
    op: MemoryOp.Update,
    memoryAssistantId: String,
    sourceConversationId: String,
    provenance: Provenance,
    recalledIds: Set<Int>,
    ownerMessage: String?,
    nowMs: Long = System.currentTimeMillis(),
): Boolean {
    val ledger = repo.beliefs
    val old = repo.getByIds(listOf(op.id)).firstOrNull()
    val oldText = old?.content
    // A row the nightly backfill has not reached yet reads as its defaults (pinned 0.90, reviewed 0.85...).
    val before = ledger?.let { quietly("belief read #${op.id}") { it.view(op.id) } }
        ?: old?.let { BeliefDefaults.of(it.id, it.tags, it.pinned, it.reviewedAt, it.content) }
    val writer = if (op.reason == "conflict") BeliefGate.Writer.EXTRACTION_CONFLICT else BeliefGate.Writer.EXTRACTION_UPDATE
    val preserved = oldText == null || Reconsolidation.anchorsPreserved(oldText, op.content)
    if (!BeliefGate.mayRewrite(writer, before, preserved, nowMs)) {
        Log.i(TAG, "update of #${op.id} held back: it drops a date, number or name the row holds")
        ledger?.let { beliefs ->
            quietly("contradiction note #${op.id}") {
                beliefs.addEvidence(
                    op.id,
                    contradiction(sourceConversationId, Reconsolidation.note("Held back: ", op.content)),
                )
            }
        }
        return false
    }
    val hyper = ledger != null && Reconsolidation.startsHypercorrection(writer, op.id in recalledIds, before)
    // The new text is his own words: the belief re-anchors on them (a correction must not start
    // "unsure"), and the old text is kept as a neutral note; its full text is in the revision.
    repo.updateContent(op.id, op.content, memoryAssistantId, reason = op.reason, provenance = provenance.copy(reanchor = true))
    if (hyper && ledger != null) {
        quietly("correction note #${op.id}") {
            ledger.addEvidence(
                op.id,
                contradiction(sourceConversationId, Reconsolidation.note("Corrected: ", oldText)).copy(polarity = 0, weight = 0.0),
            )
        }
    }
    if (hyper && ledger != null) {
        quietly("hypercorrection start #${op.id}") {
            // The revision the update just wrote holds the wrong text the probes look for.
            val revisionId = repo.revisionsFor(op.id).maxByOrNull { it.id }?.id
            val cue = (ownerMessage?.takeIf { it.isNotBlank() } ?: op.content).take(Reconsolidation.CUE_MAX_CHARS)
            ledger.startHypercorrection(op.id, revisionId, cue, nowMs)
        }
    }
    return true
}

private fun contradiction(conversationId: String, note: String) = EvidenceInput(
    polarity = -1,
    channel = EvidenceChannel.CONTRADICTION,
    independenceKey = EvidenceKeys.contradiction(conversationId),
    weight = EvidenceWeights.CONTRADICTION,
    conversationId = conversationId,
    note = note,
)

/** A belief-side write that must never cost the text write it rides with; failures are logged. */
private suspend fun <T> quietly(what: String, block: suspend () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Log.w(TAG, "$what failed", e)
    null
}

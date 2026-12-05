package me.rerere.rikkahub.data.commitments

import android.util.Log
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.ai.memory.saydo.SayDoEvents
import me.rerere.rikkahub.data.db.dao.BehaviorDao
import me.rerere.rikkahub.data.db.dao.CommitmentDao
import me.rerere.rikkahub.data.db.dao.IntentionCueDao
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import me.rerere.rikkahub.data.db.entity.IntentionCueEntity
import me.rerere.rikkahub.data.intentions.CueEvent
import me.rerere.rikkahub.data.intentions.CueOrigins
import me.rerere.rikkahub.data.intentions.CueSpec
import me.rerere.rikkahub.data.intentions.CueStates
import me.rerere.rikkahub.data.intentions.Intentions

private const val TAG = "CommitmentStore"

/** Statuses a commitment row can hold. */
object CommitmentStatus {
    const val OPEN = "open"
    const val DONE = "done"
    const val DROPPED = "dropped"
    const val SNOOZED = "snoozed"
}

/**
 * The exact alarm a dated commitment rings at (the app's is service.CommitmentDueAlarms). Arming
 * again replaces the commitment's alarm; a time already past arms nothing. [guessed]: true when the
 * extractor chose the time (it rings only in waking hours), false when he set it himself (it rings
 * when he said), null to keep what was recorded for this commitment (nothing recorded counts as
 * guessed).
 */
interface CommitmentAlarms {
    fun arm(id: String, dueAt: Long, guessed: Boolean? = null)
    fun cancel(id: String)

    /** The commitment is deleted: its alarm and what was recorded for it go. */
    fun forget(id: String) = cancel(id)
}

/**
 * SOTA plan 2.2 - read/write surface over the commitment ledger. Extracted drafts are
 * inserted as OPEN rows; the source conversation is preserved for trust + deep links.
 */
class CommitmentStore(
    private val dao: CommitmentDao,
    /** Memory plan 2.2 (say-do) - a commitment closed is logged as it happens; null = not logged. */
    private val behaviorDao: BehaviorDao? = null,
    /**
     * Memory plan 3.3 - the cue that brings a commitment back to mind ("when Ilqar writes"). A
     * provider, not the instance: [Intentions] reads this store too, so DI hands it over lazily.
     * Null = no cues are attached.
     */
    private val intentions: (() -> Intentions)? = null,
    /** The cue rows, read for the page chips and the tool's list; null = none shown. */
    private val cueDao: IntentionCueDao? = null,
    /** Matches an extracted app or place name to an installed app or a known place; null keeps the names. */
    private val cueTargets: CueTargets? = null,
    /**
     * T2 - a to-do with a due time rings at that time: armed when the time is set, moved when it
     * changes, cancelled when the row is done, dropped or deleted. Null = no alarms (the hourly
     * nudge pass alone).
     */
    private val dueAlarms: CommitmentAlarms? = null,
) {

    companion object {
        /** How long a closed loop stays closed against the nightly pass. */
        const val NIGHTLY_REOPEN_QUIET_MS = 14L * 24 * 60 * 60 * 1000
    }

    val allFlow: Flow<List<CommitmentEntity>> = dao.allFlow()
    val openFlow: Flow<List<CommitmentEntity>> = dao.openFlow()
    val openCountFlow: Flow<Int> = dao.openCountFlow()

    suspend fun add(
        text: String,
        dueAt: Long? = null,
        sourceConversationId: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val id = UUID.randomUUID().toString()
        dao.upsert(
            CommitmentEntity(
                id = id,
                text = text.trim(),
                status = CommitmentStatus.OPEN,
                dueAt = dueAt,
                sourceConversationId = sourceConversationId,
                createdAt = nowMs,
                updatedAt = nowMs,
            ),
        )
        dueAt?.let { dueAlarms?.arm(id, it, guessed = false) }
        return id
    }

    /**
     * Gives open commitment [id] a new due time, or none ([dueAt] null): its alarm moves with it.
     * False when no row has that id.
     */
    suspend fun setDue(id: String, dueAt: Long?, nowMs: Long = System.currentTimeMillis()): Boolean {
        val changed = dao.setDue(id, dueAt, CommitmentStatus.OPEN, nowMs) > 0
        if (changed) {
            if (dueAt != null) dueAlarms?.arm(id, dueAt, guessed = false) else dueAlarms?.cancel(id)
        }
        return changed
    }

    /**
     * Extraction used to insert every draft as a fresh row, so the same promise
     * re-stated across turns accumulated parallel OPEN rows, each nudging on its own clock
     * (the ledger multiplied and re-nagged). Drafts now reconcile against the live ledger
     * first, mirroring memory's reconcileExtracted: normalized-equal or near-duplicate
     * (token Jaccard >= 0.8) rows are UPDATED - richer text wins, a missing due date fills
     * in - and only genuinely new promises insert. Returns the number actually inserted.
     */
    suspend fun addDrafts(
        drafts: List<CommitmentDraft>,
        sourceConversationId: String?,
        nowMs: Long = System.currentTimeMillis(),
        /**
         * Drafts matching a row closed since this time are skipped. Only the nightly pass sets it:
         * it reads yesterday's transcript, where a loop the owner has since closed still looks
         * open. A promise made in a live chat is new, so extraction leaves it null.
         */
        skipClosedSinceMs: Long? = null,
        /**
         * Also skip a draft that only [sameLoop] matches. Only the nightly pass sets it: its loops
         * reword a promise extraction already wrote ("Ask Ilqar about..." for "Reply to Ilqar
         * about..."), where a live chat's new wording is a new promise. The strict match against
         * every live row comes first; a loose-only match means "already covered", so the draft is
         * dropped and his row keeps its own text.
         */
        looseMatch: Boolean = false,
    ): Int {
        if (drafts.isEmpty()) return 0
        val same: (String, String) -> Boolean = if (looseMatch) ::sameLoop else ::sameCommitment
        val live = dao.activeOnce().toMutableList()
        val recentlyClosed = skipClosedSinceMs?.let { dao.closedSince(it) }.orEmpty()
        var inserted = 0
        for (draft in drafts) {
            val trimmed = draft.text.trim()
            if (trimmed.isEmpty()) continue
            if (recentlyClosed.any { same(it.text, trimmed) }) continue
            val match = live.firstOrNull { sameCommitment(it.text, trimmed) }
            if (match == null && looseMatch && live.any { sameLoop(it.text, trimmed) }) continue
            if (match == null) {
                val row = CommitmentEntity(
                    id = UUID.randomUUID().toString(),
                    text = trimmed,
                    status = CommitmentStatus.OPEN,
                    dueAt = draft.dueAt,
                    sourceConversationId = sourceConversationId,
                    createdAt = nowMs,
                    updatedAt = nowMs,
                )
                dao.upsert(row)
                row.dueAt?.let { dueAlarms?.arm(row.id, it, guessed = true) }
                live += row
                inserted++
                // An implicit cue waits for his OK: it stays a draft until he taps Arm.
                draft.cue?.let { attachCue(row.id, it, CueOrigins.IMPLICIT, armed = false) }
            } else {
                // The same promise said again, now with its situation: the cue joins the row,
                // never replacing one he already has.
                val cue = draft.cue
                if (cue != null && cueDao != null && cueDao.get(match.id) == null) {
                    attachCue(match.id, cue, CueOrigins.IMPLICIT, armed = false)
                }
                val mergedText = if (trimmed.length > match.text.length) trimmed else match.text
                val mergedDue = match.dueAt ?: draft.dueAt
                val mergedSource = match.sourceConversationId ?: sourceConversationId
                if (mergedText != match.text || mergedDue != match.dueAt || mergedSource != match.sourceConversationId) {
                    val updated = match.copy(
                        text = mergedText,
                        dueAt = mergedDue,
                        sourceConversationId = mergedSource,
                        updatedAt = nowMs,
                    )
                    // Column-scoped and only while open: [match] is a snapshot, and writing it back
                    // whole undid a Done, Drop or Snooze he made since, or brought a deleted row back.
                    // The richer text goes in only while the row still holds the text read here, so
                    // an edit he made since the read, longer or shorter, is never written over.
                    val merged = dao.mergeExtracted(match.id, match.text, mergedText, draft.dueAt, sourceConversationId, nowMs) > 0
                    // A promise said again with its day: the open row now rings then (unless it
                    // got a time of its own meanwhile, which COALESCE kept).
                    if (merged && match.dueAt == null && mergedDue != null) {
                        dao.get(match.id)?.takeIf { it.dueAt == mergedDue }?.let { dueAlarms?.arm(match.id, mergedDue, guessed = true) }
                    }
                    live[live.indexOf(match)] = updated
                }
            }
        }
        return inserted
    }

    suspend fun setStatus(
        id: String,
        status: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val changed = dao.setStatus(id, status, nowMs) > 0
        if (changed) {
            logClosed(id, status, nowMs)
            if (status == CommitmentStatus.DONE || status == CommitmentStatus.DROPPED) {
                closeCue(id)
                dueAlarms?.cancel(id)
            }
            // Reopened with its time still ahead: it rings again.
            if (status == CommitmentStatus.OPEN) dueAlarms?.let { alarms -> dao.get(id)?.dueAt?.let { alarms.arm(id, it) } }
        }
        return changed
    }

    /** Memory plan 3.3 - each commitment's cue row, by commitment id; empty when cues are not wired. */
    suspend fun cues(): Map<String, IntentionCueEntity> =
        cueDao?.all()?.associateBy { it.commitmentId }.orEmpty()

    /** An extracted or agent-given cue on commitment [id]; an app or place name is matched first. */
    suspend fun attachCue(id: String, cue: CueDraft, origin: String, armed: Boolean): Boolean {
        val targets = cueTargets
        val spec = (if (targets != null) targets.specOf(cue) else cueSpecOf(cue, emptyList(), emptyList()))
            ?: return false
        return attachCue(id, spec, origin, armed)
    }

    /** [spec] on commitment [id]; false when cues are not wired or the write failed (logged). */
    suspend fun attachCue(id: String, spec: CueSpec, origin: String, armed: Boolean): Boolean {
        val provider = intentions ?: return false
        return try {
            provider().attach(id, spec, origin, armed)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "cue for commitment $id not attached", e)
            false
        }
    }

    /** A closed commitment's cue is done too; a failure is logged and the close stands. */
    private suspend fun closeCue(id: String) {
        val provider = intentions ?: return
        val rows = cueDao ?: return
        try {
            val cue = rows.get(id) ?: return
            if (cue.state !in CueStates.TERMINAL) provider().answer(id, CueEvent.CommitmentClosed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "cue for closed commitment $id not updated", e)
        }
    }

    /** Done or dropped goes to the say-do log at once; a failure is logged and the status stands. */
    private suspend fun logClosed(id: String, status: String, nowMs: Long) {
        val behavior = behaviorDao ?: return
        val event = SayDoEvents.commitmentClosed(id, status, nowMs) ?: return
        try {
            behavior.insert(event)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "say-do event for commitment $id ($status) not written", e)
        }
    }

    /** Snooze: push the due time out; the row stays snoozed until the time passes, then rings. */
    suspend fun snooze(
        id: String,
        untilMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = (dao.setDue(id, untilMs, CommitmentStatus.SNOOZED, nowMs) > 0).also { changed ->
        if (changed) dueAlarms?.arm(id, untilMs)
    }

    /**
     * Elapsed snoozes return to the open ledger (the entity
     * contract); callers run this before selecting open rows.
     */
    suspend fun reopenDueSnoozes(nowMs: Long = System.currentTimeMillis()): Int =
        dao.reopenDueSnoozes(nowMs)

    suspend fun delete(id: String): Boolean {
        val deleted = dao.deleteById(id) > 0
        if (deleted) dueAlarms?.forget(id)
        // The cue goes with its commitment (no foreign key); through Intentions when wired, so the
        // cue sources stop watching for it at once. A failure leaves an orphan, logged.
        if (deleted && (intentions != null || cueDao != null)) {
            try {
                val provider = intentions
                if (provider != null) provider().remove(id) else cueDao?.delete(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "cue of deleted commitment $id not removed", e)
            }
        }
        return deleted
    }
}

/** Lowercase, punctuation-stripped, whitespace-collapsed comparison form. */
internal fun normalizeCommitmentText(text: String): String = java.text.Normalizer.normalize(
    // Turkic dotless i folds to i; the combining dot that "İ" lowercases to is dropped with the other marks.
    text.lowercase().replace('\u0131', 'i'),
    java.text.Normalizer.Form.NFKD,
)
    .replace(Regex("[\\p{M}]+"), "")
    // Contractions must fold to one token BEFORE punctuation splitting, or "I'll" becomes
    // "i ll" and the "ll" fragment skews the token overlap.
    .replace("'", "")
    .replace("\u2019", "")
    // Letters and digits of any script: an ASCII-only class turned Azerbaijani or Russian text
    // into nothing (so duplicates were never found) or into a bare number two different
    // promises shared (so they were merged).
    .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
    .replace(Regex("\\s+"), " ")
    .trim()

/**
 * Filler words carry no promise identity; dropping them keeps "call mom on
 * Friday" and "call mom friday" comparable (0.75 raw Jaccard -> 1.0 after the drop).
 */
private val COMMITMENT_FILLER_TOKENS = setOf(
    "i", "ill", "i'll", "im", "the", "a", "an", "to", "on", "of", "for", "and", "my", "at", "by",
)

/**
 * True when two commitments are the same promise: normalized-equal, or token
 * Jaccard >= 0.8 on filler-stripped tokens (catches rephrasings like "I'll call mom on
 * Friday" vs "call mom Friday").
 */
internal fun sameCommitment(a: String, b: String): Boolean {
    val na = normalizeCommitmentText(a)
    val nb = normalizeCommitmentText(b)
    if (na.isEmpty() || nb.isEmpty()) return false
    if (na == nb) return true
    val ta = na.split(" ").filter { it !in COMMITMENT_FILLER_TOKENS }.toSet()
    val tb = nb.split(" ").filter { it !in COMMITMENT_FILLER_TOKENS }.toSet()
    if (ta.isEmpty() || tb.isEmpty()) return na == nb
    val union = ta.union(tb).size
    return union > 0 && ta.intersect(tb).size.toDouble() / union >= 0.8
}

/**
 * The nightly pass's looser match: [sameCommitment], or the same Jaccard >= 0.8 once filler words
 * and the first word (the verb) are dropped, with at least 2 words left on each side. "Reply to
 * Ilqar about the dataset" and "Ask Ilqar about the dataset" are one loop; "Call mom" and "Text
 * mom" keep one word each, so they stay two. "Call mom Friday" and "Text mom Friday" do fold: the
 * nightly pass then drops its loop as already covered and never rewrites his row.
 */
internal fun sameLoop(a: String, b: String): Boolean {
    if (sameCommitment(a, b)) return true
    fun objectWords(text: String): Set<String> = normalizeCommitmentText(text).split(" ")
        .filter { it.isNotEmpty() && it !in COMMITMENT_FILLER_TOKENS }
        .drop(1)
        .toSet()
    val ta = objectWords(a)
    val tb = objectWords(b)
    if (ta.size < 2 || tb.size < 2) return false
    return ta.intersect(tb).size.toDouble() / ta.union(tb).size >= 0.8
}

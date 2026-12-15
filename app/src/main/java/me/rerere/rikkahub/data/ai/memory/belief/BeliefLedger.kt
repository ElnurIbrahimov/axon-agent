package me.rerere.rikkahub.data.ai.memory.belief

import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.data.db.dao.BeliefDao
import me.rerere.rikkahub.data.db.entity.MemoryBeliefEntity
import me.rerere.rikkahub.data.db.entity.MemoryEvidenceEntity
import java.time.Instant
import java.time.ZoneId

private const val TAG = "BeliefLedger"
private const val HOUR_MS = 60L * 60 * 1000
private const val DAY_MS = 24 * HOUR_MS

/**
 * Plan 1.4 - the belief of each memory and the evidence behind it (memory_belief and
 * memory_evidence, keyed by memory id). Owned by MemoryRepository, which keeps it in step with
 * inserts, merges and restores; night steps use it for re-tests and correction probes.
 *
 * Confidence is always recomputed from conf0 and the whole evidence table, so a write that races
 * another one heals on the next. Rows are never deleted with their memory: a delete is undone
 * by [reassign], and only [pruneOrphans] removes rows of memories gone for good.
 */
class BeliefLedger(
    private val dao: BeliefDao,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    companion object {
        /** The re-test interval when none was scheduled. */
        const val DEFAULT_INTERVAL_DAYS = 7.0
        const val MAX_INTERVAL_DAYS = 365.0
        const val FAIL_INTERVAL_DAYS = 3.0

        /** A failed re-test opens the belief to rewriting this long. */
        const val LABILE_MS = 48 * HOUR_MS
        const val HYPER_FIRST_PROBE_MS = DAY_MS
        const val HYPER_SECOND_PROBE_MS = 7 * DAY_MS

        /** Where [startHypercorrection] keeps his correcting message in meta_json. */
        const val HYPER_CUE_KEY = "hyper_cue"

        private const val HYPER_CUE_MAX = 500
        private const val HEDGE_MAX = 80
        private const val NOTE_MAX = 200
        private const val VIEW_CHUNK = 500

        /** The cue [startHypercorrection] stored, or null. */
        fun hyperCueOf(metaJson: String?): String? =
            metaObject(metaJson)?.get(HYPER_CUE_KEY)?.let { it as? JsonPrimitive }?.contentOrNull

        /** Say-do: which way a behaviour belief points ("shorter", "lists", "done"...), in meta_json. */
        const val BEHAVIOR_DIRECTION_KEY = "direction"

        /** Say-do: "false" once the habit no longer holds, in meta_json. */
        const val BEHAVIOR_HOLDS_KEY = "holds"

        /** The direction [setBehavior] stored, or null. */
        fun behaviorDirectionOf(metaJson: String?): String? =
            metaObject(metaJson)?.get(BEHAVIOR_DIRECTION_KEY)?.let { it as? JsonPrimitive }?.contentOrNull

        /** Whether the habit holds, as [setBehavior] stored it; null when never stored. */
        fun behaviorHoldsOf(metaJson: String?): Boolean? =
            metaObject(metaJson)?.get(BEHAVIOR_HOLDS_KEY)?.let { it as? JsonPrimitive }?.contentOrNull?.toBooleanStrictOrNull()
    }

    /**
     * A memory was just written with [provenance]. Without a belief, one is made: source, his
     * hedge words (from [Provenance.hedge], never sniffed from the text), conf0 and language;
     * the chat it came from is noted as neutral evidence, so saying it there again adds nothing.
     * With a belief, only his own edit (OWNER) re-anchors it; the evidence keeps counting.
     */
    suspend fun recordNew(memoryId: Int, provenance: Provenance) {
        val now = clock()
        val existing = dao.getBelief(memoryId)
        if (existing != null && provenance.source != BeliefSource.OWNER && !provenance.reanchor) return
        // New text (his edit or his correction): evidence about the old text stops counting; the
        // neutral notes ("first said here", "Corrected: ...") stay as the row's history.
        if (existing != null) dao.deleteSignedEvidenceFor(memoryId)
        val hedgeWords = provenance.hedge?.trim()?.takeIf { it.isNotEmpty() }?.take(HEDGE_MAX)
        // A hedge the lexicon does not know ("I believe") still counts, as a weak one.
        val hedge = hedgeWords?.let { BeliefMath.hedgeOf(it) ?: Hedge(it, HedgeStrength.WEAK) }
        val conf0 = BeliefMath.conf0(provenance, hedge)
        provenance.conversationId?.takeIf { it.isNotBlank() }?.let { conversationId ->
            dao.insertEvidence(
                MemoryEvidenceEntity(
                    memoryId = memoryId,
                    polarity = 0,
                    channel = EvidenceChannel.SAID,
                    independenceKey = EvidenceKeys.said(conversationId),
                    weight = 0.0,
                    sourceConversationId = conversationId,
                    note = "first said here",
                    atMs = now,
                ),
            )
        }
        if (existing == null) {
            dao.insertBeliefIfAbsent(
                MemoryBeliefEntity(
                    memoryId = memoryId,
                    sourceType = provenance.source.wire,
                    hedge = hedgeWords,
                    conf0 = conf0,
                    confidence = conf0,
                    lang = provenance.lang,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        } else {
            dao.upsertBelief(
                existing.copy(
                    sourceType = provenance.source.wire,
                    hedge = hedgeWords,
                    conf0 = conf0,
                    lang = provenance.lang ?: existing.lang,
                    backfilled = false,
                    updatedAt = now,
                ),
            )
        }
        recomputeBelief(dao, memoryId, now)
    }

    /**
     * Records one piece of evidence and recomputes confidence, support and against. A memory
     * without a belief gets a default one first (said, 0.70). False when the same
     * (memory, independence key) was already counted.
     */
    suspend fun addEvidence(memoryId: Int, input: EvidenceInput): Boolean {
        val now = clock()
        if (!insertEvidence(memoryId, input, now)) return false
        ensureBelief(memoryId, now)
        recomputeBelief(dao, memoryId, now)
        return true
    }

    /** The stored belief, or null when the memory has none yet (use [BeliefDefaults.of]). */
    suspend fun view(memoryId: Int): BeliefView? = dao.getBelief(memoryId)?.toBeliefView()

    /** The stored beliefs of [ids]; ids without one are absent from the map. */
    suspend fun views(ids: Collection<Int>): Map<Int, BeliefView> {
        if (ids.isEmpty()) return emptyMap()
        return ids.distinct().chunked(VIEW_CHUNK)
            .flatMap { dao.beliefsFor(it) }
            .associate { it.memoryId to it.toBeliefView() }
    }

    /** A memory's evidence, newest first. */
    suspend fun evidence(memoryId: Int, limit: Int = 10): List<MemoryEvidenceEntity> =
        dao.evidenceFor(memoryId)
            .sortedWith(compareByDescending<MemoryEvidenceEntity> { it.atMs }.thenByDescending { it.id })
            .take(limit.coerceAtLeast(0))

    /** Opens the belief to rewriting until [untilMs]; a later window already set is never shortened. */
    suspend fun markLabile(memoryId: Int, untilMs: Long) {
        val now = clock()
        val row = ensureBelief(memoryId, now)
        dao.upsertBelief(row.copy(labileUntil = maxOf(row.labileUntil ?: 0L, untilMs), updatedAt = now))
    }

    /** Quiet beliefs are never asked about. */
    suspend fun setQuiet(memoryId: Int, quiet: Boolean) {
        val now = clock()
        val row = if (quiet) ensureBelief(memoryId, now) else dao.getBelief(memoryId) ?: return
        if (row.quiet == quiet) return
        dao.upsertBelief(row.copy(quiet = quiet, updatedAt = now))
    }

    /** A memory came back under [newId] (undo, "Recently deleted"): its rows follow it. */
    suspend fun reassign(oldId: Int, newId: Int) {
        if (oldId == newId) return
        dao.reassign(oldId, newId)
        recomputeBelief(dao, newId, clock())
    }

    /**
     * [fromId] was merged into [toId]: its evidence moves over (a key [toId] already holds stays
     * behind), [toId] is recomputed, and [fromId]'s belief goes.
     */
    suspend fun moveEvidence(fromId: Int, toId: Int) {
        if (fromId == toId) return
        dao.reassignEvidence(fromId, toId)
        recomputeBelief(dao, toId, clock())
        dao.deleteBelief(fromId)
    }

    /**
     * Deletes the belief, evidence and idea rows of memories in neither [liveIds] nor
     * [trashOriginalIds]. Ids above the highest id in either set are kept: memory ids are never
     * reused, so those belong to memories written (or restored) after the caller read the sets.
     * A habit he dismissed keeps its belief row alone ([setHabitDismissed]). Returns how many
     * memories' rows went.
     */
    suspend fun pruneOrphans(liveIds: Set<Int>, trashOriginalIds: Set<Int>): Int {
        val newestKnown = maxOf(liveIds.maxOrNull() ?: 0, trashOriginalIds.maxOrNull() ?: 0)
        val dismissedHabits = dao.allBeliefs().filter(::isHabitDismissed).mapTo(HashSet()) { it.memoryId }
        val named = HashSet<Int>().apply {
            addAll(dao.beliefMemoryIds())
            addAll(dao.evidenceMemoryIds())
            addAll(dao.ideaMemoryIds())
        }
        val orphans = named.filter { it <= newestKnown && it !in liveIds && it !in trashOriginalIds && it !in dismissedHabits }
        orphans.forEach { id ->
            dao.deleteBelief(id)
            dao.deleteEvidenceFor(id)
            dao.deleteIdea(id)
        }
        if (orphans.isNotEmpty()) Log.i(TAG, "pruned the belief rows of ${orphans.size} memories gone for good")
        return orphans.size
    }

    /** Schedules a spaced re-test: what to check ([testJson]), when, and the current interval. */
    suspend fun scheduleTest(memoryId: Int, testJson: String?, nextAtMs: Long, intervalDays: Double) {
        val now = clock()
        val row = ensureBelief(memoryId, now)
        dao.upsertBelief(
            row.copy(testJson = testJson, nextTestAt = nextAtMs, testIntervalDays = cleanInterval(intervalDays), updatedAt = now),
        )
    }

    /**
     * A re-test's outcome. Pass: the interval doubles (at most a year) with re-test evidence
     * (+0.8). Fail: back to 3 days with evidence against (-1.2). Either way the labile window is
     * left as it was: a missed re-test is not his contradiction, so the extractor is not invited to
     * rewrite the row.
     */
    suspend fun recordTestResult(memoryId: Int, passed: Boolean, nowMs: Long = clock()) {
        ensureBelief(memoryId, nowMs)
        insertEvidence(
            memoryId,
            EvidenceInput(
                polarity = if (passed) 1 else -1,
                channel = EvidenceChannel.RETEST,
                independenceKey = EvidenceKeys.retest(dayOf(nowMs)),
                weight = if (passed) EvidenceWeights.RETEST_PASS else EvidenceWeights.RETEST_FAIL,
                note = if (passed) "re-test passed" else "re-test failed",
            ),
            nowMs,
        )
        val row = dao.getBelief(memoryId) ?: return
        val interval = if (passed) {
            (cleanInterval(row.testIntervalDays ?: DEFAULT_INTERVAL_DAYS) * 2).coerceAtMost(MAX_INTERVAL_DAYS)
        } else {
            FAIL_INTERVAL_DAYS
        }
        val tested = row.copy(
            testIntervalDays = interval,
            testPasses = row.testPasses + if (passed) 1 else 0,
            testFails = row.testFails + if (passed) 0 else 1,
            lastTestedAt = nowMs,
            nextTestAt = nowMs + (interval * DAY_MS).toLong(),
            labileUntil = row.labileUntil,
        )
        dao.upsertBelief(beliefWithEvidence(tested, dao.evidenceFor(memoryId), nowMs))
    }

    /** Beliefs whose re-test is due by [nowMs], the most overdue first. */
    suspend fun dueTests(nowMs: Long, limit: Int): List<MemoryBeliefEntity> =
        dao.dueTests(nowMs, limit.coerceAtLeast(0))

    /**
     * He corrected a belief Axon was sure of: probe recall with [cue] (his correcting message,
     * kept in meta_json) after a day, then after a week.
     */
    suspend fun startHypercorrection(memoryId: Int, revisionId: Long?, cue: String, nowMs: Long = clock()) {
        val row = ensureBelief(memoryId, nowMs)
        dao.upsertBelief(
            row.copy(
                hyperStage = 1,
                hyperDueAt = nowMs + HYPER_FIRST_PROBE_MS,
                hyperRevisionId = revisionId,
                metaJson = withMeta(row.metaJson, HYPER_CUE_KEY, cue.trim().take(HYPER_CUE_MAX)),
                updatedAt = nowMs,
            ),
        )
    }

    /** Corrections whose next probe is due by [nowMs], the most overdue first. */
    suspend fun dueHypercorrections(nowMs: Long, limit: Int): List<MemoryBeliefEntity> =
        dao.dueHypercorrections(nowMs, limit.coerceAtLeast(0))

    /**
     * A probe's outcome. Stage 1 passed -> stage 2 in a week; stage 2 passed -> done, with re-test
     * evidence. Failed -> the stage stays and the probe comes back in a day (the caller decides
     * about a pin or importance).
     */
    suspend fun advanceHypercorrection(memoryId: Int, passed: Boolean, nowMs: Long = clock()) {
        val row = dao.getBelief(memoryId) ?: return
        if (row.hyperStage <= 0) return
        if (!passed) {
            dao.upsertBelief(row.copy(hyperDueAt = nowMs + DAY_MS, updatedAt = nowMs))
            return
        }
        if (row.hyperStage == 1) {
            dao.upsertBelief(row.copy(hyperStage = 2, hyperDueAt = nowMs + HYPER_SECOND_PROBE_MS, updatedAt = nowMs))
            return
        }
        insertEvidence(
            memoryId,
            EvidenceInput(
                polarity = 1,
                channel = EvidenceChannel.RETEST,
                independenceKey = EvidenceKeys.retest(dayOf(nowMs)),
                weight = EvidenceWeights.RETEST_PASS,
                note = "the correction held",
            ),
            nowMs,
        )
        val current = dao.getBelief(memoryId) ?: return
        dao.upsertBelief(beliefWithEvidence(current.copy(hyperStage = 0, hyperDueAt = null), dao.evidenceFor(memoryId), nowMs))
    }

    /** He was asked about this belief (a "Check this" card): not again soon. */
    suspend fun markAsked(memoryId: Int, nowMs: Long = clock()) {
        val row = ensureBelief(memoryId, nowMs)
        dao.upsertBelief(row.copy(askedAt = nowMs, updatedAt = nowMs))
    }

    /**
     * Memory plan 2.2 (say-do) - a belief learned from what he did: [k] of [n] recent votes on
     * [dimension] went [direction]. The posterior [confidence] becomes its starting confidence, so
     * his own answers (owner evidence) still move it. [holds] false = the habit no longer holds.
     * Null [direction] / [holds] keep what was stored.
     */
    suspend fun setBehavior(
        memoryId: Int,
        dimension: String,
        k: Int,
        n: Int,
        confidence: Double,
        direction: String? = null,
        holds: Boolean? = null,
    ) {
        val now = clock()
        val row = dao.getBelief(memoryId) ?: MemoryBeliefEntity(
            memoryId = memoryId,
            sourceType = BeliefSource.DID.wire,
            conf0 = BeliefMath.CONF0_DID,
            confidence = BeliefMath.CONF0_DID,
            createdAt = now,
            updatedAt = now,
        ).also { dao.insertBeliefIfAbsent(it) }
        var meta = row.metaJson
        if (direction != null) meta = withMeta(meta, BEHAVIOR_DIRECTION_KEY, direction)
        if (holds != null) meta = withMeta(meta, BEHAVIOR_HOLDS_KEY, holds.toString())
        val start = if (confidence.isFinite()) confidence.coerceIn(0.01, 0.99) else row.conf0
        dao.upsertBelief(row.copy(dimension = dimension, didK = k, didN = n, conf0 = start, metaJson = meta, updatedAt = now))
        recomputeBelief(dao, memoryId, now)
    }

    /** Memory plan 2.2 - every belief learned from what he did (a row with a dimension), deleted memories' included. */
    suspend fun behaviorRows(): List<MemoryBeliefEntity> = dao.allBeliefs().filter { it.dimension != null }

    /**
     * He deleted the habit memory [memoryId] stood for (or, [dismissed] false, brought it back).
     * The mark outlives the bin: [pruneOrphans] keeps a dismissed habit's belief, quiet and with no
     * test or probe due, so the nightly habit writer never writes the same habit again.
     */
    suspend fun setHabitDismissed(memoryId: Int, dismissed: Boolean) {
        val row = dao.getBelief(memoryId) ?: return
        if (isHabitDismissed(row) == dismissed) return
        val now = clock()
        dao.upsertBelief(
            if (dismissed) {
                row.copy(
                    metaJson = BeliefMeta.with(row.metaJson, BeliefMeta.HABIT_DISMISSED, JsonPrimitive(now)),
                    quiet = true,
                    nextTestAt = null,
                    hyperStage = 0,
                    hyperDueAt = null,
                    labileUntil = null,
                    updatedAt = now,
                )
            } else {
                row.copy(metaJson = BeliefMeta.without(row.metaJson, BeliefMeta.HABIT_DISMISSED), quiet = false, updatedAt = now)
            },
        )
    }

    /** The ids of [ids] whose belief came from Axon's own inference (a journal page, an insight). */
    suspend fun inferredIds(ids: Collection<Int>): Set<Int> =
        ids.distinct().chunked(VIEW_CHUNK).flatMap { dao.beliefsFor(it) }
            .filter { it.sourceType == BeliefSource.INFERRED.wire }
            .mapTo(HashSet()) { it.memoryId }

    /** For each of [ids] the staleness pass judged, the text version it judged ([markStaleJudged]). */
    suspend fun staleJudged(ids: Collection<Int>): Map<Int, Long> =
        ids.distinct().chunked(VIEW_CHUNK).flatMap { dao.beliefsFor(it) }
            .mapNotNull { row -> BeliefMeta.long(row.metaJson, BeliefMeta.STALE_JUDGED)?.let { row.memoryId to it } }
            .toMap()

    /** Memories a failed hypercorrection probe suggests pinning that he has not answered yet. */
    suspend fun pinSuggestionIds(): Set<Int> =
        dao.allBeliefs().filter { BeliefMeta.has(it.metaJson, BeliefMeta.HYPER_PIN_SUGGESTED) }.mapTo(HashSet()) { it.memoryId }

    /**
     * His answer to a pin suggestion. Yes: the pin counts as a probe pin (its note stays when he
     * unpins later). No: remembered, so the probe does not suggest it again.
     */
    suspend fun answerPinSuggestion(memoryId: Int, pinned: Boolean, nowMs: Long = clock()) {
        val row = dao.getBelief(memoryId) ?: return
        val meta = BeliefMeta.with(
            BeliefMeta.without(row.metaJson, BeliefMeta.HYPER_PIN_SUGGESTED),
            if (pinned) BeliefMeta.HYPER_PIN else BeliefMeta.HYPER_PIN_DECLINED,
            JsonPrimitive(nowMs),
        )
        dao.upsertBelief(row.copy(metaJson = meta, updatedAt = nowMs))
    }

    /**
     * A waiting pin suggestion settled outside the check-up: he pinned the row himself ([pinned],
     * which counts as his yes) or deleted it (the mark goes). Nothing when none waits.
     */
    suspend fun settlePinSuggestion(memoryId: Int, pinned: Boolean, nowMs: Long = clock()) {
        val row = dao.getBelief(memoryId) ?: return
        if (!BeliefMeta.has(row.metaJson, BeliefMeta.HYPER_PIN_SUGGESTED)) return
        if (pinned) {
            answerPinSuggestion(memoryId, pinned = true, nowMs = nowMs)
        } else {
            dao.upsertBelief(row.copy(metaJson = BeliefMeta.without(row.metaJson, BeliefMeta.HYPER_PIN_SUGGESTED), updatedAt = nowMs))
        }
    }

    /** The staleness pass judged [memoryId] at its text of [versionMs]; nothing for a row with no belief. */
    suspend fun markStaleJudged(memoryId: Int, versionMs: Long) {
        val row = dao.getBelief(memoryId) ?: return
        dao.upsertBelief(row.copy(metaJson = BeliefMeta.with(row.metaJson, BeliefMeta.STALE_JUDGED, JsonPrimitive(versionMs))))
    }

    /** Inserts a default belief from [BeliefDefaults] when the memory has none; true when inserted. */
    suspend fun seedDefault(view: BeliefView): Boolean {
        val now = clock()
        val inserted = dao.insertBeliefIfAbsent(view.toBackfillRow(now)) != -1L
        if (inserted) recomputeBelief(dao, view.memoryId, now)
        return inserted
    }

    private suspend fun insertEvidence(memoryId: Int, input: EvidenceInput, now: Long): Boolean =
        dao.insertEvidence(
            MemoryEvidenceEntity(
                memoryId = memoryId,
                polarity = input.polarity.coerceIn(-1, 1),
                channel = input.channel,
                independenceKey = input.independenceKey,
                weight = if (input.weight.isFinite()) input.weight else 0.0,
                sourceConversationId = input.conversationId,
                ref = input.ref,
                note = input.note?.take(NOTE_MAX),
                atMs = now,
            ),
        ) != -1L

    /** The memory's belief, made first when missing: said, 0.70, marked backfilled (a default, not a recorded source). */
    private suspend fun ensureBelief(memoryId: Int, now: Long): MemoryBeliefEntity {
        dao.getBelief(memoryId)?.let { return it }
        val row = MemoryBeliefEntity(
            memoryId = memoryId,
            sourceType = BeliefSource.SAID.wire,
            conf0 = BeliefDefaults.PLAIN,
            confidence = BeliefDefaults.PLAIN,
            backfilled = true,
            createdAt = now,
            updatedAt = now,
        )
        dao.insertBeliefIfAbsent(row)
        return dao.getBelief(memoryId) ?: row
    }

    private fun cleanInterval(days: Double): Double =
        if (days.isFinite() && days > 0) days.coerceAtMost(MAX_INTERVAL_DAYS) else DEFAULT_INTERVAL_DAYS

    private fun dayOf(ms: Long): String = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate().toString()

    private fun withMeta(metaJson: String?, key: String, value: String): String {
        val base = metaObject(metaJson) ?: JsonObject(emptyMap())
        return JsonObject(base + (key to JsonPrimitive(value))).toString()
    }
}

/** [metaJson] as an object; null when empty, and (logged) when it does not parse. */
private fun metaObject(metaJson: String?): JsonObject? {
    if (metaJson.isNullOrBlank()) return null
    return try {
        Json.parseToJsonElement(metaJson) as? JsonObject
    } catch (e: IllegalArgumentException) {
        Log.w(TAG, "memory_belief.meta_json does not parse", e)
        null
    }
}

/** A say-do habit he deleted ([BeliefLedger.setHabitDismissed]). */
internal fun isHabitDismissed(row: MemoryBeliefEntity): Boolean = BeliefMeta.has(row.metaJson, BeliefMeta.HABIT_DISMISSED)

/** [row] with confidence, support and against from [evidence]; an owner confirmation is an OWNER row with polarity +1. */
internal fun beliefWithEvidence(row: MemoryBeliefEntity, evidence: List<MemoryEvidenceEntity>, nowMs: Long): MemoryBeliefEntity {
    val ownerConfirms = evidence.count { it.channel == EvidenceChannel.OWNER && it.polarity > 0 }
    return row.copy(
        confidence = BeliefMath.confidence(row.conf0, evidence, ownerConfirms),
        support = evidence.count { it.polarity > 0 },
        against = evidence.count { it.polarity < 0 },
        updatedAt = nowMs,
    )
}

/** Recomputes a stored belief from its evidence; nothing when the memory has no belief row. */
internal suspend fun recomputeBelief(dao: BeliefDao, memoryId: Int, nowMs: Long) {
    val row = dao.getBelief(memoryId) ?: return
    dao.upsertBelief(beliefWithEvidence(row, dao.evidenceFor(memoryId), nowMs))
}

/** A [BeliefDefaults] view as a stored row (backfilled = true). */
internal fun BeliefView.toBackfillRow(nowMs: Long) = MemoryBeliefEntity(
    memoryId = memoryId,
    sourceType = source.wire,
    hedge = hedge,
    conf0 = conf0,
    confidence = conf0,
    backfilled = true,
    createdAt = nowMs,
    updatedAt = nowMs,
)

fun MemoryBeliefEntity.toBeliefView(): BeliefView = BeliefView(
    memoryId = memoryId,
    source = BeliefSource.fromWire(sourceType) ?: BeliefSource.SAID,
    hedge = hedge,
    conf0 = conf0,
    confidence = confidence,
    support = support,
    against = against,
    lastTestedAt = lastTestedAt,
    nextTestAt = nextTestAt,
    labileUntil = labileUntil,
    hyperStage = hyperStage,
    quiet = quiet,
    backfilled = backfilled,
    defaulted = false,
)

package me.rerere.rikkahub.data.ai.memory.belief

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.ai.memory.IMPORTANCE_HIGH
import me.rerere.rikkahub.data.ai.memory.MemoryAnchors
import me.rerere.rikkahub.data.ai.memory.isArchivedMemory
import me.rerere.rikkahub.data.ai.memory.memoryAnchorsOf
import me.rerere.rikkahub.data.ai.memory.memoryKindOf
import me.rerere.rikkahub.data.ai.memory.memorySlotOf
import me.rerere.rikkahub.data.db.dao.BeliefDao
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.entity.MemoryBeliefEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.MEMORY_OTHER_PERSON_WORDS
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.memorySubjectTokens
import me.rerere.rikkahub.data.repository.tokenOverlap

private const val TAG = "Hypercorrection"

/** What one night of hypercorrection probes came to. */
data class HyperNight(val checked: Int, val passed: Int, val failed: Int) {
    override fun toString(): String = "$checked checked, $passed passed, $failed failed"
}

/**
 * Hypercorrection probes (plan section 2): a correction of a memory Axon used while sure of it is
 * checked again a day and a week later. The probe re-runs recall (the plain ranking, without the
 * relevance check) with his correcting message as the cue. It passes when the corrected row is in
 * the top [TOP_K] and no other live row still carrying the old, wrong anchor is. A failure suggests
 * a pin for him to approve (at most [MAX_PINS] such pins, tracked in meta_json) or else raises it
 * to importance 3, and brings the re-tests of its neighbours forward. Content is never rewritten here.
 */
class HypercorrectionProbe(
    private val repo: MemoryRepository,
    private val ledger: BeliefLedger,
    private val beliefDao: BeliefDao,
    private val memoryDao: MemoryDAO,
    private val recall: suspend (scope: String, cue: String) -> List<AssistantMemory> = { scope, cue ->
        repo.getMemoriesForInjectionSemantic(scope, cue, conversationKey = RECALL_KEY)
    },
    /**
     * Recall by meaning reaches the corrected row tonight: his cue embeds and the row holds a vector
     * of the current model. Without that (no model, a failing call, or a model switch the backfill
     * has not caught up with) recall runs on words alone and the probe has no fair verdict.
     */
    private val meaningReaches: suspend (cue: String, memoryId: Int) -> Boolean = { cue, memoryId ->
        repo.cosineToRows(cue, listOf(memoryId))?.containsKey(memoryId) == true
    },
) {
    suspend fun run(nowMs: Long): HyperNight = check(ledger.dueHypercorrections(nowMs, MAX_PER_NIGHT), nowMs)

    /** Probes [due] (at most [MAX_PER_NIGHT]), each on its own: one failing row never stops the rest. */
    suspend fun check(due: List<MemoryBeliefEntity>, nowMs: Long): HyperNight {
        var checked = 0
        var passed = 0
        var failed = 0
        for (row in due.take(MAX_PER_NIGHT)) {
            try {
                val outcome = probe(row, nowMs) ?: continue
                checked++
                if (outcome) passed++ else failed++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "probe of #${row.memoryId} failed", e)
            }
        }
        return HyperNight(checked, passed, failed)
    }

    /**
     * True / false for a probe that ran; null when the memory is gone (its probes are retired) or
     * recall by meaning does not reach the row tonight ([meaningReaches]): words alone may miss his
     * correcting message, and a probe that failed for that pinned a row by itself. It then waits a
     * day like a failed probe (no pin, no evidence), so a row that never gets a vector does not stay
     * the most overdue and take a nightly slot for good.
     */
    private suspend fun probe(row: MemoryBeliefEntity, nowMs: Long): Boolean? {
        val memory = memoryDao.getMemoryById(row.memoryId)
        if (memory == null) {
            Log.i(TAG, "#${row.memoryId} is gone; its probe is retired")
            ledger.advanceHypercorrection(row.memoryId, true, nowMs)
            return null
        }
        val cue = BeliefLedger.hyperCueOf(row.metaJson)?.takeIf { it.isNotBlank() } ?: memory.content
        if (!meaningReaches(cue, memory.id)) {
            Log.i(TAG, "#${row.memoryId}: recall by meaning does not reach it tonight, probe moved to a later night")
            // The ledger's retry step: only the due time moves a day; the stage and the row stay as they are.
            ledger.advanceHypercorrection(row.memoryId, passed = false, nowMs = nowMs)
            return null
        }
        val wrongText = row.hyperRevisionId?.let { revisionId ->
            repo.revisionsFor(row.memoryId).firstOrNull { it.id == revisionId }?.content
        }
        val served = recall(memory.assistantId, cue)
        val ok = judge(row.memoryId, memory.content, wrongText, served)
        ledger.advanceHypercorrection(row.memoryId, ok, nowMs)
        if (!ok) remedy(memory, nowMs)
        Log.i(TAG, "#${row.memoryId} stage ${row.hyperStage}: ${if (ok) "passed" else "failed"}")
        return ok
    }

    /**
     * A failed probe: a pin suggestion for him to approve in the memory check-up (while fewer than
     * [MAX_PINS] probe pins are pinned or waiting for his answer) or importance 3; neighbours
     * re-tested soon. A pin is his to give: the probe used to pin the row itself, and pinned it
     * again after he had taken the pin off. A pin he removed frees its place (its note stays in
     * meta_json); a suggestion he declined is not made again for that row.
     */
    private suspend fun remedy(memory: MemoryEntity, nowMs: Long) {
        val belief = beliefDao.getBelief(memory.id)
        // Waiting for his answer, or already answered: no, or yes and he took the pin off later.
        val answered = belief != null && (
            BeliefMeta.has(belief.metaJson, BeliefMeta.HYPER_PIN_SUGGESTED) ||
                BeliefMeta.has(belief.metaJson, BeliefMeta.HYPER_PIN_DECLINED) ||
                BeliefMeta.has(belief.metaJson, BeliefMeta.HYPER_PIN)
            )
        if (!memory.pinned && belief != null && !answered) {
            val all = beliefDao.allBeliefs()
            val probePinned = all.filter { BeliefMeta.has(it.metaJson, BeliefMeta.HYPER_PIN) }.map { it.memoryId }
            val pins = probePinned.chunked(500).sumOf { ids -> memoryDao.getByIds(ids).count { it.pinned } }
            // Only suggestions he can still be shown hold a place: a deleted, pinned or archived
            // row's mark used to count for good.
            val waiting = all.filter { BeliefMeta.has(it.metaJson, BeliefMeta.HYPER_PIN_SUGGESTED) }.map { it.memoryId }
                .chunked(500).sumOf { ids -> memoryDao.getByIds(ids).count { !it.pinned && !isArchivedMemory(it.tags) } }
            if (pins + waiting < MAX_PINS) {
                beliefDao.upsertBelief(
                    belief.copy(
                        metaJson = BeliefMeta.with(belief.metaJson, BeliefMeta.HYPER_PIN_SUGGESTED, JsonPrimitive(nowMs)),
                        updatedAt = nowMs,
                    ),
                )
                Log.i(TAG, "#${memory.id}: a pin is suggested after a failed probe (${pins + waiting + 1} of $MAX_PINS)")
            } else {
                repo.setImportance(memory.id, IMPORTANCE_HIGH)
                Log.i(TAG, "#${memory.id} raised to importance 3 after a failed probe (pins full)")
            }
        }
        val siblings = repo.extractionCandidates(memory.assistantId, memory.content, SIBLINGS + 1)
            .filter { it.id != memory.id }
            .take(SIBLINGS)
        for (sibling in siblings) {
            val belief = beliefDao.getBelief(sibling.id) ?: continue
            val test = belief.testJson ?: continue
            val interval = belief.testIntervalDays
                ?: SpacedRetest.firstIntervalDays(memoryKindOf(sibling.tags), memorySlotOf(sibling.tags) != null)
            ledger.scheduleTest(sibling.id, test, nowMs, interval)
        }
    }

    companion object {
        /** Probes a night. */
        const val MAX_PER_NIGHT = 5

        /** Rows a failed probe may hold pinned at once. */
        const val MAX_PINS = 5

        /** The corrected row must rank this high. */
        const val TOP_K = 5

        /** Neighbours whose re-tests a failure brings forward. */
        const val SIBLINGS = 3

        /** The recall-signal cache key the probes record under (never a real conversation's). */
        const val RECALL_KEY = "__hypercorrection__"

        /**
         * Pass: [correctedId] is among the top [TOP_K] of [served] (pinned rows of others ride every
         * prompt, so they do not take its places), and no other row there, or pinned, still states
         * what [wrongText] said and [correctedText] no longer does. Without the wrong text (no
         * revision) only the rank is judged.
         */
        fun judge(correctedId: Int, correctedText: String, wrongText: String?, served: List<AssistantMemory>): Boolean {
            val pinnedOthers = served.filter { it.pinned && it.id != correctedId }
            val top = served.filterNot { it.pinned && it.id != correctedId }.take(TOP_K)
            if (top.none { it.id == correctedId }) return false
            if (wrongText.isNullOrBlank()) return true
            val wrong = wrongAnchors(memoryAnchorsOf(wrongText), memoryAnchorsOf(correctedText))
            if (wrong.isEmpty()) return true
            return (top + pinnedOthers).none { row ->
                row.id != correctedId && carriesWrongAnchor(row.content, wrongText, wrong)
            }
        }

        /** The dates, numbers and names (and a negation) the wrong text stated that the corrected one does not. */
        internal fun wrongAnchors(wrong: MemoryAnchors, corrected: MemoryAnchors): Set<String> = buildSet {
            (wrong.dates - corrected.dates).forEach { add("date:$it") }
            (wrong.numbers - corrected.numbers).forEach { add("number:$it") }
            (wrong.names - corrected.names).forEach { add("name:$it") }
            if (wrong.negated && !corrected.negated) add("negated")
        }

        /** [content] says what [wrongText] said: a wrong anchor of its own, about the same subject. */
        internal fun carriesWrongAnchor(content: String, wrongText: String, wrong: Set<String>): Boolean {
            val own = memoryAnchorsOf(content)
            val carries = own.dates.any { "date:$it" in wrong } ||
                own.numbers.any { "number:$it" in wrong } ||
                own.names.any { "name:$it" in wrong } ||
                ("negated" in wrong && own.negated)
            if (!carries) return false
            // "His sister lives in Lisbon" is not the owner's old "lives in Lisbon".
            val extra = memorySubjectTokens(content) - memorySubjectTokens(wrongText)
            if (extra.any { it in MEMORY_OTHER_PERSON_WORDS }) return false
            return tokenOverlap(content, wrongText) >= SAME_SUBJECT_OVERLAP
        }

        private const val SAME_SUBJECT_OVERLAP = 0.5
    }
}

package me.rerere.rikkahub.data.ai.memory.belief

import android.util.Log
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.ai.memory.memoryEventDate
import me.rerere.rikkahub.data.ai.memory.memoryKindOf
import me.rerere.rikkahub.data.ai.memory.memorySlotOf
import me.rerere.rikkahub.data.ai.memory.probes.EvidenceProbe
import me.rerere.rikkahub.data.ai.memory.probes.ProbeTypes
import me.rerere.rikkahub.data.db.dao.BeliefDao
import me.rerere.rikkahub.data.db.entity.MemoryBeliefEntity

private const val TAG = "SpacedRetest"

private const val DAY_MS = 24L * 60 * 60 * 1000

/**
 * A belief's re-test, as stored in memory_belief.test_json: a probe from the fixed list with its
 * params, or a question for the owner ([ProbeTypes.ASK]).
 */
data class RetestSpec(val type: String, val params: JsonObject, val question: String? = null) {
    fun toJson(): String = buildJsonObject {
        put("type", type)
        put("params", params)
        question?.let { put("question", it) }
    }.toString()

    companion object {
        /** The stored test, or null (logged) when it is missing or unreadable. */
        fun parse(testJson: String?): RetestSpec? {
            if (testJson.isNullOrBlank()) return null
            val obj = try {
                Json.parseToJsonElement(testJson) as? JsonObject
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "unreadable test_json (${testJson.length} chars)", e)
                null
            } ?: return null
            val type = (obj["type"] as? JsonPrimitive)?.contentOrNull?.trim() ?: return null
            val params = obj["params"] as? JsonObject ?: JsonObject(emptyMap())
            val question = (obj["question"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            return RetestSpec(type, params, question)
        }
    }
}

/**
 * Spaced re-tests of Axon's own beliefs (plan section 2): when a belief is first tested, how the
 * night's re-tests are chosen, and running them.
 */
object SpacedRetest {
    /** Re-tests a night. */
    const val NIGHTLY_BUDGET = 10

    /** A belief's need when nothing says how much it matters soon (replay arrives in Batch 2). */
    const val UNKNOWN_NEED = 0.5

    /** Below this coverage a probe was not watching: no evidence either way. */
    const val MIN_COVERAGE = 0.6

    /** Due rows read before ranking. */
    const val DUE_SCAN = 200

    /** Days to a belief's first test, by kind: fact/slot 7, behaviour 14, preference/procedure 30, person 60. */
    fun firstIntervalDays(kind: String?, hasSlot: Boolean): Double = when {
        hasSlot -> 7.0
        kind == "behavior" -> 14.0
        kind == "preference" || kind == "procedure" -> 30.0
        kind == "person" -> 60.0
        else -> 7.0
    }

    /**
     * When a belief with [tags] is first tested, and the interval that leaves: an event the day
     * after its day (now, when that has passed), anything else [firstIntervalDays] from now.
     */
    fun firstTest(tags: String?, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Pair<Long, Double> {
        val event = memoryEventDate(tags)
        if (event != null) {
            val at = event.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val nextAt = maxOf(at, nowMs)
            return nextAt to maxOf(1.0, (nextAt - nowMs).toDouble() / DAY_MS)
        }
        val days = firstIntervalDays(memoryKindOf(tags), memorySlotOf(tags) != null)
        return (nowMs + (days * DAY_MS).toLong()) to days
    }

    /** need × (1 + overdue / interval): a belief that matters and is long overdue goes first. */
    fun priority(row: MemoryBeliefEntity, nowMs: Long, need: Double?): Double {
        val interval = (row.testIntervalDays ?: 7.0).coerceAtLeast(0.5)
        val overdueDays = ((nowMs - (row.nextTestAt ?: nowMs)).coerceAtLeast(0L)).toDouble() / DAY_MS
        return (need ?: UNKNOWN_NEED) * (1.0 + overdueDays / interval)
    }

    /** Tonight's re-tests: due rows with a test, best [priority] first, at most [budget]. */
    fun pick(
        due: List<MemoryBeliefEntity>,
        nowMs: Long,
        need: (Int) -> Double? = { null },
        budget: Int = NIGHTLY_BUDGET,
    ): List<MemoryBeliefEntity> = due
        .filter { it.testJson != null && (it.nextTestAt ?: Long.MAX_VALUE) <= nowMs }
        .sortedWith(compareByDescending<MemoryBeliefEntity> { priority(it, nowMs, need(it.memoryId)) }.thenBy { it.memoryId })
        .take(budget)

    /**
     * What a probe's [outcome] says about the belief: a presence probe ([ProbeTypes.PRESENCE]) that
     * saw nothing is no evidence (null); a hit, or a probe that can see a real "no", counts as it is.
     */
    fun evidenceOutcome(type: String, outcome: Boolean?): Boolean? =
        if (outcome == false && type in ProbeTypes.PRESENCE) null else outcome

    /** The local day of [nowMs] as yyyy-MM-dd (evidence keys). */
    internal fun day(nowMs: Long, zone: ZoneId): String = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().toString()
}

/** What one night of re-tests came to. */
data class RetestNight(val passed: Int, val failed: Int, val notWatching: Int, val asked: Int) {
    override fun toString(): String = "$passed passed, $failed failed, $notWatching not watching, $asked to ask"
}

/**
 * Runs tonight's re-tests ([SpacedRetest.pick]). A probe result with coverage of at least
 * [SpacedRetest.MIN_COVERAGE] becomes re-test evidence and the ledger moves the next test; a probe
 * that was not watching (a permission is missing, the record is gone), or a presence probe that saw
 * nothing ([SpacedRetest.evidenceOutcome]), leaves the belief alone and tries again after its interval. An [ProbeTypes.ASK] test queues a pending "Check this" question
 * in meta_json ([BeliefMeta.CHECK_CARD]); the owner's answer is his evidence.
 */
class SpacedRetestRunner(
    private val ledger: BeliefLedger,
    private val beliefDao: BeliefDao,
    private val probes: Map<String, EvidenceProbe>,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    suspend fun run(nowMs: Long, need: (Int) -> Double? = { null }): RetestNight =
        runOn(ledger.dueTests(nowMs, SpacedRetest.DUE_SCAN), nowMs, need)

    suspend fun runOn(due: List<MemoryBeliefEntity>, nowMs: Long, need: (Int) -> Double? = { null }): RetestNight {
        var passed = 0
        var failed = 0
        var notWatching = 0
        var asked = 0
        for (row in SpacedRetest.pick(due, nowMs, need)) {
            try {
                when (retest(row, nowMs)) {
                    true -> passed++
                    false -> failed++
                    null -> if (RetestSpec.parse(row.testJson)?.type == ProbeTypes.ASK) asked++ else notWatching++
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "re-test of #${row.memoryId} failed", e)
            }
        }
        return RetestNight(passed, failed, notWatching, asked)
    }

    /** True / false for a re-test that saw the answer; null when it could not (or asks the owner). */
    private suspend fun retest(row: MemoryBeliefEntity, nowMs: Long): Boolean? {
        val interval = row.testIntervalDays ?: 7.0
        val spec = RetestSpec.parse(row.testJson)
        if (spec == null) {
            Log.w(TAG, "#${row.memoryId} has no readable test; left to the next make-testable pass")
            ledger.scheduleTest(row.memoryId, null, nowMs + (interval * DAY_MS).toLong(), interval)
            return null
        }
        if (spec.type == ProbeTypes.ASK) {
            queueCheckCard(row, spec, nowMs)
            ledger.scheduleTest(row.memoryId, row.testJson, nowMs + (interval * DAY_MS).toLong(), interval)
            return null
        }
        val probe = probes[spec.type]
        if (probe == null) {
            Log.w(TAG, "#${row.memoryId}: no probe '${spec.type}' tonight")
            ledger.scheduleTest(row.memoryId, row.testJson, nowMs + (interval * DAY_MS).toLong(), interval)
            return null
        }
        val since = row.lastTestedAt ?: row.createdAt
        val result = probe.check(spec.params, since..nowMs)
        val outcome = SpacedRetest.evidenceOutcome(spec.type, result.outcome)
        if (result.coverage < SpacedRetest.MIN_COVERAGE || outcome == null) {
            // "I wasn't watching", nothing to see yet, or no mention/call/SMS: no evidence either way.
            Log.i(TAG, "#${row.memoryId} ${spec.type}: no answer (${result.note}, coverage ${result.coverage})")
            ledger.scheduleTest(row.memoryId, row.testJson, nowMs + (interval * DAY_MS).toLong(), interval)
            return null
        }
        val passed = outcome
        // Same key as the ledger's own, so the night's result counts once whoever writes it first.
        ledger.addEvidence(
            row.memoryId,
            EvidenceInput(
                polarity = if (passed) 1 else -1,
                channel = EvidenceChannel.RETEST,
                independenceKey = EvidenceKeys.retest(SpacedRetest.day(nowMs, zone)),
                weight = if (passed) EvidenceWeights.RETEST_PASS else EvidenceWeights.RETEST_FAIL,
                ref = spec.type,
                note = result.note.take(Reconsolidation.NOTE_MAX_CHARS),
            ),
        )
        ledger.recordTestResult(row.memoryId, passed, nowMs)
        return passed
    }

    private suspend fun queueCheckCard(row: MemoryBeliefEntity, spec: RetestSpec, nowMs: Long) {
        val question = spec.question ?: (spec.params["question"] as? JsonPrimitive)?.contentOrNull ?: return
        if (row.quiet) return
        val fresh = beliefDao.getBelief(row.memoryId) ?: return
        if (BeliefMeta.has(fresh.metaJson, BeliefMeta.CHECK_CARD)) return
        val card = buildJsonObject {
            put("question", question.take(MAX_QUESTION_CHARS))
            put("at", nowMs)
        }
        beliefDao.upsertBelief(fresh.copy(metaJson = BeliefMeta.with(fresh.metaJson, BeliefMeta.CHECK_CARD, card), updatedAt = nowMs))
        Log.i(TAG, "#${row.memoryId}: a Check this question is waiting")
    }

    private companion object {
        const val MAX_QUESTION_CHARS = 200
    }
}

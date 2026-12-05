package me.rerere.rikkahub.subagent

import android.util.Log
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.utils.JsonInstant
import java.time.Instant
import java.time.ZoneId

private const val TAG = "SubAgentBudget"

/**
 * Aggregate daily token budget for sub-agent runs.
 *
 * The ledger is the only durable place sub-agent cost data lives, so terminal runs stamp
 * their token usage into `metadata_json` (tokens_in/tokens_out) and dispatch sums today's
 * rows before admitting a new run. Pure decision + pure metadata builder are unit-tested;
 * the Room/ledger read is bounded (recent rows only).
 */
internal object SubAgentBudget {

    data class Usage(val inputTokens: Long, val outputTokens: Long) {
        val total: Long get() = inputTokens + outputTokens
    }

    sealed class Decision {
        data object Ok : Decision()
        data class Exceeded(val usedTokens: Long, val budgetTokens: Long) : Decision() {
            /** The budget is a constant, so the only way past it is the next day. */
            val detail: String
                get() = "sub-agent token budget for today is used up ($usedTokens of $budgetTokens tokens). It starts again tomorrow."
        }
    }

    fun decide(usedTokens: Long, budgetTokens: Long = SubAgentDefaults.DAILY_TOKEN_BUDGET): Decision =
        if (budgetTokens > 0 && usedTokens >= budgetTokens) {
            Decision.Exceeded(usedTokens, budgetTokens)
        } else {
            Decision.Ok
        }

    /** Start of the current local day (the budget window). */
    fun dayStartMs(nowMs: Long = System.currentTimeMillis(), zoneId: ZoneId = ZoneId.systemDefault()): Long =
        Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate().atStartOfDay(zoneId).toInstant().toEpochMilli()

    /** Reads token usage out of a sub-agent ledger row's metadata (0 when absent/malformed). */
    fun usageOf(metadataJson: String?): Usage {
        val obj = runCatching {
            metadataJson?.takeIf { it.isNotBlank() }?.let {
                JsonInstant.parseToJsonElement(it).jsonObject
            }
        }.getOrNull() ?: return Usage(0, 0)
        fun value(key: String): Long =
            ((obj[key] as? JsonPrimitive)?.longOrNull) ?: 0L
        return Usage(value("tokens_in"), value("tokens_out"))
    }

    /** Metadata JSON carrying the terminal token usage (merged with [existing] keys). */
    fun metadataWithUsage(existing: String?, inputTokens: Long, outputTokens: Long): JsonObject {
        val base = runCatching {
            existing?.takeIf { it.isNotBlank() }?.let {
                JsonInstant.parseToJsonElement(it).jsonObject
            }
        }.getOrNull() ?: JsonObject(emptyMap())
        return JsonObject(
            base + mapOf(
                "tokens_in" to JsonPrimitive(inputTokens),
                "tokens_out" to JsonPrimitive(outputTokens),
            ),
        )
    }

    /**
     * Sums today's sub-agent token usage from the ledger (one kind-and-day query); a failure
     * degrades to zero rather than blocking dispatch.
     */
    suspend fun usedToday(repo: AgentRunRepository, nowMs: Long = System.currentTimeMillis()): Long {
        val dayStart = dayStartMs(nowMs)
        val rows = runCatching { repo.getByKindSince(AgentRunKind.SubAgent, dayStart) }
            .onFailure { Log.w(TAG, "ledger read failed; budget degrades to 0", it) }
            .getOrDefault(emptyList())
        return rows.asSequence()
            .filter { it.kind == AgentRunKind.SubAgent.wire && it.updatedAtMs >= dayStart }
            .map { usageOf(it.metadataJson) }
            .sumOf { it.total }
    }

    /** Today's spend counted live: the ledger at the last dispatch, plus every child still working. */
    val live = LiveTally()

    /**
     * Why a working child must stop now, or null: its roster entry's per-run token cap, or
     * today's sub-agent budget counted live (so a team stops mid-run, not only at the next
     * dispatch). [runTokens] is the child's whole spend so far; [dailyTokens] today's total.
     */
    fun capStop(
        runCap: Int?,
        runTokens: Long,
        dailyTokens: Long,
        dailyBudget: Long = SubAgentDefaults.DAILY_TOKEN_BUDGET,
    ): String? = when {
        runCap != null && runCap > 0 && runTokens >= runCap -> "run_token_cap"
        decide(dailyTokens, dailyBudget) is Decision.Exceeded -> "daily_budget"
        else -> null
    }
}

/**
 * Today's sub-agent tokens, counted while runs work. The ledger only learns a run's usage when it
 * ends, so a check made at dispatch could not stop a team that was already spending. [baseline]
 * is the ledger's figure at the last [refresh] plus every run that finished since; [active] holds
 * each working child's spend so far (the loop reports it every step).
 */
internal class LiveTally {
    private val lock = Any()
    private var baseline = 0L
    private val active = HashMap<String, Long>()

    /** A fresh ledger figure (finished runs only): children still working stay on top of it. */
    fun refresh(ledgerTokens: Long) = synchronized(lock) { baseline = ledgerTokens.coerceAtLeast(0L) }

    fun start(childId: String) = synchronized(lock) { active.putIfAbsent(childId, 0L); Unit }

    /** The child's spend so far (never goes down); returns today's total. Unknown children are ignored. */
    fun report(childId: String, tokens: Long): Long = synchronized(lock) {
        active[childId]?.let { seen -> active[childId] = maxOf(seen, tokens) }
        baseline + active.values.sum()
    }

    /** The child ended: its spend joins the baseline until the next refresh reads it from the ledger. */
    fun finish(childId: String) = synchronized(lock) { active.remove(childId)?.let { baseline += it }; Unit }

    fun tokensOf(childId: String): Long = synchronized(lock) { active[childId] ?: 0L }

    fun total(): Long = synchronized(lock) { baseline + active.values.sum() }
}

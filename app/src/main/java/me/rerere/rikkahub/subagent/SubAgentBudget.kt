package me.rerere.rikkahub.subagent

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.ai.cost.CostEngine
import me.rerere.rikkahub.data.ai.cost.conversationCost
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.utils.JsonInstant
import java.time.Instant
import java.time.ZoneId

/**
 * Aggregate daily budget for sub-agent runs: tokens on every model, and money on models paid
 * per token ([paysPerToken]).
 *
 * The ledger is the only durable place sub-agent cost data lives, so terminal runs stamp
 * their usage into `metadata_json` (tokens_in/tokens_out/cost_usd) and dispatch sums today's
 * rows before admitting a new run. Pure decision + pure metadata builder are unit-tested;
 * the Room/ledger read is bounded (recent rows only).
 */
internal object SubAgentBudget {

    /** The dispatch refusal when the run log cannot be read, so today's spend is unknown. */
    const val BUDGET_UNKNOWN = "budget_unknown"

    private const val COST_KEY = "cost_usd"

    data class Usage(val inputTokens: Long, val outputTokens: Long, val costUsd: Double = 0.0) {
        val total: Long get() = inputTokens + outputTokens
    }

    /** Spend in both measures: tokens on every model, [usd] only on models paid per token. */
    data class Spend(val tokens: Long = 0L, val usd: Double = 0.0) {
        operator fun plus(other: Spend): Spend = Spend(tokens + other.tokens, usd + other.usd)
    }

    sealed class Decision {
        data object Ok : Decision()
        data class Exceeded(val usedTokens: Long, val budgetTokens: Long) : Decision() {
            /** The budget is a constant, so the only way past it is the next day. */
            val detail: String
                get() = "sub-agent token budget for today is used up ($usedTokens of $budgetTokens tokens). It starts again tomorrow."
        }

        data class MoneyExceeded(val usedUsd: Double, val budgetUsd: Double) : Decision() {
            /** A constant too: the next day is the only way past it. */
            val detail: String
                get() = "sub-agent money limit for today is used up (${CostEngine.formatUsd(usedUsd)} of " +
                    "${CostEngine.formatUsd(budgetUsd)} on pay-per-token models). It starts again tomorrow."
        }
    }

    /** The token budget first, then the money limit; a budget of 0 or less is off. */
    fun decide(
        usedTokens: Long,
        budgetTokens: Long = SubAgentDefaults.DAILY_TOKEN_BUDGET,
        usedUsd: Double = 0.0,
        budgetUsd: Double = SubAgentDefaults.DAILY_USD_BUDGET,
    ): Decision = when {
        budgetTokens > 0 && usedTokens >= budgetTokens -> Decision.Exceeded(usedTokens, budgetTokens)
        budgetUsd > 0.0 && usedUsd >= budgetUsd -> Decision.MoneyExceeded(usedUsd, budgetUsd)
        else -> Decision.Ok
    }

    /**
     * Why a new run may not start, as (error, detail), or null to let it start. [ledger] is today's
     * finished runs read from the run log, null when that read failed: today's spend is then
     * unknown, and the run is refused instead of being counted from zero.
     */
    fun admission(ledger: Spend?, tally: LiveTally = live): Pair<String, String>? {
        if (ledger == null) {
            return BUDGET_UNKNOWN to "today's sub-agent spend could not be read from the run log, so no new sub-agent " +
                "starts now. Try again in a moment."
        }
        tally.refresh(ledger)
        val today = tally.total()
        return when (val decision = decide(today.tokens, usedUsd = today.usd)) {
            Decision.Ok -> null
            is Decision.Exceeded -> "daily_budget_exceeded" to decision.detail
            is Decision.MoneyExceeded -> "daily_budget_exceeded" to decision.detail
        }
    }

    /**
     * Whether a model on [provider] is paid per token. A sign-in (Codex, Grok, Gemini) and a
     * model on the phone are not: they count toward the token budget only, even when a price is
     * listed for them.
     */
    fun paysPerToken(provider: ProviderSetting?): Boolean = when (provider) {
        is ProviderSetting.Codex,
        is ProviderSetting.Grok,
        is ProviderSetting.GeminiOAuth,
        is ProviderSetting.AICore,
        is ProviderSetting.LiteRtLocal,
        is ProviderSetting.LlamaCppLocal,
        -> false
        else -> true
    }

    /** What [messages] cost on models paid per token ([paysPerToken]); 0 when none of it has a price. */
    fun paidUsd(messages: List<UIMessage>, settings: Settings): Double {
        val paid = messages.filter { message ->
            message.usage != null &&
                paysPerToken(settings.findModelById(message.modelId)?.findProvider(settings.providers))
        }
        if (paid.isEmpty()) return 0.0
        return conversationCost(paid) { id -> settings.findModelById(id) }?.usd ?: 0.0
    }

    /** [paidUsd] while a turn runs: the reply being written counts the whole turn so far ([turnUsage]). */
    fun paidUsdSoFar(messages: List<UIMessage>, turnUsage: TokenUsage?, settings: Settings): Double {
        val last = messages.lastOrNull()
        val current = if (turnUsage != null && last != null && last.role == MessageRole.ASSISTANT) {
            messages.dropLast(1) + last.copy(usage = turnUsage)
        } else {
            messages
        }
        return paidUsd(current, settings)
    }

    /** Start of the current local day (the budget window). */
    fun dayStartMs(nowMs: Long = System.currentTimeMillis(), zoneId: ZoneId = ZoneId.systemDefault()): Long =
        Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate().atStartOfDay(zoneId).toInstant().toEpochMilli()

    /** Reads usage out of a sub-agent ledger row's metadata (0 when absent/malformed). */
    fun usageOf(metadataJson: String?): Usage {
        val obj = runCatching {
            metadataJson?.takeIf { it.isNotBlank() }?.let {
                JsonInstant.parseToJsonElement(it).jsonObject
            }
        }.getOrNull() ?: return Usage(0, 0)
        fun value(key: String): Long =
            ((obj[key] as? JsonPrimitive)?.longOrNull) ?: 0L
        val cost = (obj[COST_KEY] as? JsonPrimitive)?.doubleOrNull ?: 0.0
        return Usage(value("tokens_in"), value("tokens_out"), cost.coerceAtLeast(0.0))
    }

    /**
     * Metadata JSON carrying the terminal usage (merged with [existing] keys); [costUsd] is the
     * run's money on models paid per token, left out when null.
     */
    fun metadataWithUsage(existing: String?, inputTokens: Long, outputTokens: Long, costUsd: Double? = null): JsonObject {
        val base = runCatching {
            existing?.takeIf { it.isNotBlank() }?.let {
                JsonInstant.parseToJsonElement(it).jsonObject
            }
        }.getOrNull() ?: JsonObject(emptyMap())
        val usage = buildMap<String, JsonElement> {
            put("tokens_in", JsonPrimitive(inputTokens))
            put("tokens_out", JsonPrimitive(outputTokens))
            if (costUsd != null) put(COST_KEY, JsonPrimitive(costUsd))
        }
        return JsonObject(base + usage)
    }

    /**
     * Sums today's sub-agent usage from the ledger (one kind-and-day query), or null when the
     * ledger could not be read: then today's spend is unknown, and [admission] refuses.
     */
    suspend fun usedToday(repo: AgentRunRepository, nowMs: Long = System.currentTimeMillis()): Spend? {
        val dayStart = dayStartMs(nowMs)
        val rows = repo.getByKindSince(AgentRunKind.SubAgent, dayStart) ?: return null
        return rows.asSequence()
            .filter { it.kind == AgentRunKind.SubAgent.wire && it.updatedAtMs >= dayStart }
            .map { usageOf(it.metadataJson) }
            .fold(Spend()) { sum, usage -> sum + Spend(usage.total, usage.costUsd) }
    }

    /** Today's spend counted live: the ledger at the last dispatch, plus every child still working. */
    val live = LiveTally()

    /**
     * Why a working child must stop now, or null: its roster entry's per-run token cap, or
     * today's sub-agent budget counted live, in tokens or in money (so a team stops mid-run, not
     * only at the next dispatch). [runTokens] is the child's whole spend so far; [dailyTokens]
     * and [dailyUsd] today's totals.
     */
    fun capStop(
        runCap: Int?,
        runTokens: Long,
        dailyTokens: Long,
        dailyBudget: Long = SubAgentDefaults.DAILY_TOKEN_BUDGET,
        dailyUsd: Double = 0.0,
        usdBudget: Double = SubAgentDefaults.DAILY_USD_BUDGET,
    ): String? {
        if (runCap != null && runCap > 0 && runTokens >= runCap) return "run_token_cap"
        return when (decide(dailyTokens, dailyBudget, dailyUsd, usdBudget)) {
            Decision.Ok -> null
            is Decision.Exceeded -> "daily_budget"
            is Decision.MoneyExceeded -> "daily_money_budget"
        }
    }
}

/**
 * Today's sub-agent spend, counted while runs work. The ledger only learns a run's usage when it
 * ends, so a check made at dispatch could not stop a team that was already spending. [baseline]
 * is the ledger's figure at the last [refresh] plus every run that finished since; [active] holds
 * each working child's spend so far (the loop reports it every step).
 */
internal class LiveTally {
    private val lock = Any()
    private var baseline = SubAgentBudget.Spend()
    private val active = HashMap<String, SubAgentBudget.Spend>()

    /** A fresh ledger figure (finished runs only): children still working stay on top of it. */
    fun refresh(ledger: SubAgentBudget.Spend) = synchronized(lock) {
        baseline = SubAgentBudget.Spend(ledger.tokens.coerceAtLeast(0L), ledger.usd.coerceAtLeast(0.0))
    }

    fun start(childId: String) = synchronized(lock) { active.putIfAbsent(childId, SubAgentBudget.Spend()); Unit }

    /** The child's spend so far (neither figure goes down); returns today's total. Unknown children are ignored. */
    fun report(childId: String, tokens: Long, usd: Double = 0.0): SubAgentBudget.Spend = synchronized(lock) {
        active[childId]?.let { seen ->
            active[childId] = SubAgentBudget.Spend(maxOf(seen.tokens, tokens), maxOf(seen.usd, usd))
        }
        sum()
    }

    /** The child ended: its spend joins the baseline until the next refresh reads it from the ledger. */
    fun finish(childId: String) = synchronized(lock) { active.remove(childId)?.let { baseline += it }; Unit }

    fun tokensOf(childId: String): Long = synchronized(lock) { active[childId]?.tokens ?: 0L }

    /** A working child's spend so far; nothing for one that is not working. */
    fun spendOf(childId: String): SubAgentBudget.Spend = synchronized(lock) { active[childId] ?: SubAgentBudget.Spend() }

    fun total(): SubAgentBudget.Spend = synchronized(lock) { sum() }

    private fun sum(): SubAgentBudget.Spend = active.values.fold(baseline) { total, spend -> total + spend }
}

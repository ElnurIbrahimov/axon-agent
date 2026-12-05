package me.rerere.rikkahub.ui.components.message

import java.util.Locale
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation

/** One tool call inside the traced turn. */
data class TraceToolEntry(
    val name: String,
    val executed: Boolean,
    val denied: Boolean,
)

data class MessageTraceData(
    val modelLabel: String?,
    val providerLabel: String?,
    val durationMs: Long?,
    val promptTokens: Int?,
    val completionTokens: Int?,
    val cachedTokens: Int?,
    val totalTokens: Int?,
    val contextPercent: Int?,
    val costUsd: Double?,
    val costIsEstimate: Boolean,
    val toolEntries: List<TraceToolEntry>,
    val deniedCount: Int,
    val memoryCount: Int?,
    /** Per-row recall signals ("id:ARM:bucket:detail"), newest first. */
    val memorySignals: List<String> = emptyList(),
    val planSteps: Int?,
    val reflectionGaveUp: Boolean?,
    val stopReason: String?,
    /** Thinking tokens inside [completionTokens], when the provider reports them. */
    val reasoningTokens: Int? = null,
)

/**
 * SOTA round C - per-turn "why this answer" trace: a pure projection of one assistant
 * message into the facts that explain how it was produced (model, timing, tokens, cost,
 * tools, memory, plan/reflection, stop reason). The sheet renders it; tests pin it.
 *
 * Cost priority: provider-reported (OpenRouter `usage.cost`) wins as exact; otherwise it
 * is estimated from the model's price fields and flagged as an estimate.
 */
object MessageTrace {
    fun build(
        message: UIMessage,
        model: Model?,
        providerLabel: String?,
        contextWindow: Int?,
    ): MessageTraceData {
        val usage = message.usage
        val prompt = usage?.promptTokens?.takeIf { it > 0 }
        val cached = usage?.cachedTokens?.takeIf { it > 0 }
        val completion = usage?.completionTokens?.takeIf { it > 0 }
        val total = usage?.totalTokens?.takeIf { it > 0 }

        // A multi-step turn's promptTokens is every step's prompt added up (what was billed);
        // the context the conversation fills is the last request's prompt.
        val contextTokens = usage?.lastRequestPromptTokens?.takeIf { it > 0 } ?: prompt
        val contextPercent = if (contextTokens != null && contextWindow != null && contextWindow > 0) {
            (contextTokens.toLong() * 100L / contextWindow.toLong()).toInt()
        } else {
            null
        }

        val providerCost = usage?.cost
        val priceCost = usage?.let { u ->
            val m = model ?: return@let null
            val pp = m.pricePromptPerToken
            val cp = m.priceCompletionPerToken
            if (pp == null && cp == null) return@let null
            val cachedCount = u.cachedTokens.coerceAtLeast(0)
            val uncached = (u.promptTokens - cachedCount).coerceAtLeast(0)
            val writes = u.cacheWriteTokens.coerceAtLeast(0).coerceAtMost(uncached)
            val writes1h = u.cacheWrite1hTokens.coerceAtLeast(0).coerceAtMost(writes)
            val writePremium = (m.priceCacheWritePerToken
                ?: (pp ?: 0.0) * me.rerere.rikkahub.data.ai.cost.CostEngine.CACHE_WRITE_FALLBACK_MULTIPLIER) - (pp ?: 0.0)
            val hourPremium = (pp ?: 0.0) * (me.rerere.rikkahub.data.ai.cost.CostEngine.CACHE_WRITE_1H_MULTIPLIER - 1.0)
            uncached * (pp ?: 0.0) +
                (writes - writes1h) * writePremium.coerceAtLeast(0.0) +
                writes1h * hourPremium +
                cachedCount * (m.priceCachedPromptPerToken ?: pp ?: 0.0) +
                u.completionTokens * (cp ?: 0.0)
        }
        val costUsd = providerCost ?: priceCost
        val costIsEstimate = providerCost == null && priceCost != null

        val entries = message.getTools().map { tool ->
            TraceToolEntry(
                name = tool.toolName,
                executed = tool.isExecuted,
                denied = tool.approvalState is ToolApprovalState.Denied,
            )
        }

        val recalled = message.annotations.filterIsInstance<UIMessageAnnotation.RecalledMemory>()
        val planSteps = message.annotations
            .filterIsInstance<UIMessageAnnotation.Plan>()
            .firstOrNull()?.steps?.size
        val reflectionGaveUp = message.annotations
            .filterIsInstance<UIMessageAnnotation.Reflection>()
            .firstOrNull()?.gaveUp

        return MessageTraceData(
            modelLabel = model?.let { me.rerere.rikkahub.ui.components.message.tools.prettyModelName(it.displayName, it.modelId) },
            providerLabel = providerLabel?.takeIf { it.isNotBlank() },
            durationMs = durationMs(message),
            promptTokens = prompt,
            completionTokens = completion,
            cachedTokens = cached,
            totalTokens = total,
            contextPercent = contextPercent,
            costUsd = costUsd,
            costIsEstimate = costIsEstimate,
            toolEntries = entries,
            deniedCount = entries.count { it.denied },
            memoryCount = if (recalled.isEmpty()) null else recalled.sumOf { it.count },
            memorySignals = recalled.flatMap { it.signals },
            planSteps = planSteps,
            reflectionGaveUp = reflectionGaveUp,
            stopReason = message.stopReason,
            reasoningTokens = usage?.reasoningTokens?.takeIf { it > 0 },
        )
    }

    private fun durationMs(message: UIMessage): Long? {
        val finished = message.finishedAt ?: return null
        return runCatching {
            val zone = TimeZone.currentSystemDefault()
            finished.toInstant(zone).toEpochMilliseconds() -
                message.createdAt.toInstant(zone).toEpochMilliseconds()
        }.getOrNull()?.takeIf { it >= 0 }
    }

    /** "12.4s" under a minute; "2m 03s" beyond. */
    fun formatDuration(ms: Long): String {
        val seconds = ms / 1000.0
        return if (seconds < 60) {
            String.format(Locale.US, "%.1fs", seconds)
        } else {
            val minutes = (ms / 60_000).toInt()
            val rest = ((ms % 60_000) / 1000).toInt()
            String.format(Locale.US, "%dm %02ds", minutes, rest)
        }
    }

    /** "$0.0031" style; 4 decimals under a cent, 3 under a dollar, else 2. */
    fun formatCost(usd: Double): String {
        val decimals = when {
            usd < 0.01 -> 4
            usd < 1.0 -> 3
            else -> 2
        }
        return "$" + String.format(Locale.US, "%.${decimals}f", usd)
    }

    /** "web_search ×2, read_url" - name-grouped tool summary. */
    fun toolSummary(entries: List<TraceToolEntry>): String =
        entries.groupBy { it.name }
            .map { (name, calls) -> if (calls.size > 1) "$name ×${calls.size}" else name }
            .joinToString(", ")
}

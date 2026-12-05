package me.rerere.rikkahub.costguards

import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation

/**
 * Phase 15 — pure-function token aggregator over a [Conversation]. Walks the currently-
 * selected branch (one message per node, picked via `selectIndex`), sums every
 * non-null [TokenUsage], and reports the running totals.
 *
 * The aggregator is intentionally read-only — it never mutates the conversation or the
 * assistant settings. The generation loop now enforces the
 * hard cap itself ([aggregate] over the live message list + classify per step); the chat
 * header pill remains future work.
 *
 * v1 surface:
 *   - LLM-callable tool (`check_token_usage`) returns the totals + budget status so the
 *     model can self-stop or notify the user.
 *   - Future Compose / Telegram surfaces collect the same numbers.
 */
object TokenBudgetTracker {

    data class Totals(
        val inputTokens: Long,
        val outputTokens: Long,
        val totalTokens: Long,
        val perMessageMax: Long,
        val messageCount: Int,
    )

    enum class BudgetStatus {
        UNDER_SOFT,
        WARN,            // crossed soft, below hard
        OVER_HARD,       // crossed hard
        NO_BUDGET,       // no caps configured
    }

    data class Snapshot(
        val totals: Totals,
        val softCap: Int?,
        val hardCap: Int?,
        val status: BudgetStatus,
    )

    fun aggregate(conversation: Conversation): Totals {
        val selected = conversation.messageNodes.mapNotNull { node -> node.messages.getOrNull(node.selectIndex) }
        return aggregate(selected)
    }

    /**
     * Aggregate over a live message list (the generation
     * loop's working set): same sums as [aggregate], so the loop can enforce the hard cap
     * without loading the persisted conversation.
     */
    /**
     * The spend while a turn is running: like [aggregate], but the in-progress reply counts the
     * WHOLE turn ([turnUsage], every step so far) instead of the usage on the message, which the
     * loop clears and refills per step. Checking only the message let a 30-step turn spend a
     * million tokens past the hard cap; the cap only bit on the next send.
     */
    fun aggregateTurn(messages: List<UIMessage>, baselineTotalTokens: Long, turnUsage: TokenUsage?): Totals {
        val last = messages.lastOrNull()
        if (turnUsage == null || last == null || last.role != me.rerere.ai.core.MessageRole.ASSISTANT) {
            return aggregate(messages, baselineTotalTokens)
        }
        return aggregate(messages.dropLast(1) + last.copy(usage = turnUsage), baselineTotalTokens)
    }

    fun aggregate(messages: List<UIMessage>, baselineTotalTokens: Long = 0L): Totals {
        var input = 0L
        var output = 0L
        var total = 0L
        var perMax = 0L
        var count = 0
        for (msg in messages) {
            val usage = msg.usage ?: continue
            input += usage.promptTokens.toLong()
            output += usage.completionTokens.toLong()
            val totalThis = (usage.totalTokens.takeIf { it > 0 }
                ?: (usage.promptTokens + usage.completionTokens)).toLong()
            total += totalThis
            if (totalThis > perMax) perMax = totalThis
            count++
        }
        return Totals(
            inputTokens = input,
            outputTokens = output,
            // Usage of messages not in [messages] (compacted or outside the window).
            totalTokens = total + baselineTotalTokens.coerceAtLeast(0L),
            perMessageMax = perMax,
            messageCount = count,
        )
    }

    fun classify(totals: Totals, softCap: Int?, hardCap: Int?): BudgetStatus {
        // No budget configured → no-budget. Spec calls this "off"; tool surface shows
        // numbers but doesn't recommend action.
        if (softCap == null && hardCap == null) return BudgetStatus.NO_BUDGET
        if (hardCap != null && totals.totalTokens >= hardCap) return BudgetStatus.OVER_HARD
        if (softCap != null && totals.totalTokens >= softCap) return BudgetStatus.WARN
        return BudgetStatus.UNDER_SOFT
    }

    fun snapshot(conversation: Conversation, softCap: Int?, hardCap: Int?): Snapshot {
        val totals = aggregate(conversation)
        return Snapshot(
            totals = totals,
            softCap = softCap,
            hardCap = hardCap,
            status = classify(totals, softCap, hardCap),
        )
    }
}

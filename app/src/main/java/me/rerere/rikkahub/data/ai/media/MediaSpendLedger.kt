package me.rerere.rikkahub.data.ai.media

import java.util.concurrent.ConcurrentHashMap

/**
 * Paid-media call accounting. Token budgets count tokens only,
 * so a conversation could stay UNDER_SOFT while spending real money per image/video call.
 * This ledger counts media calls per conversation (kind -> count) and is surfaced through
 * `check_token_usage` and the budget-alert notification.
 *
 * Session-scoped by design: the count answers "what has this conversation spent in this
 * session", which is the number a user needs while watching a run. Cleared on delete.
 */
object MediaSpendLedger {

    private val counts = ConcurrentHashMap<String, MutableMap<String, Int>>()

    /** [kind] is "image" | "edit" | "video"; [n] is the number of paid outputs produced. */
    fun record(conversationId: String?, kind: String, n: Int = 1) {
        if (conversationId.isNullOrBlank() || n <= 0) return
        counts.computeIfAbsent(conversationId) { ConcurrentHashMap() }
            .merge(kind, n) { a, b -> a + b }
    }

    fun snapshot(conversationId: String?): Map<String, Int> {
        if (conversationId.isNullOrBlank()) return emptyMap()
        return counts[conversationId]?.toMap() ?: emptyMap()
    }

    fun totalCalls(conversationId: String?): Int = snapshot(conversationId).values.sum()

    fun clear(conversationId: String) {
        counts.remove(conversationId)
    }
}

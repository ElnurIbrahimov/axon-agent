package me.rerere.rikkahub.data.ai.memory

import android.content.Context
import androidx.core.content.edit
import me.rerere.rikkahub.data.model.AssistantMemory

/** Why a memory is in this week's review. */
/** [OUTDATED]: a newer memory may have replaced this one (M2); the owner says which holds. */
/** [PIN]: he corrected it and recall still missed it; pinning keeps it in every reply, if he says so. */
enum class ReviewReason { OUTDATED, CONFLICT, PIN, DUPLICATE, NEW, STALE, USED }

/** [other] is the newer memory a [ReviewReason.DUPLICATE] card would be merged into. */
data class ReviewPick(val memory: AssistantMemory, val reason: ReviewReason, val other: AssistantMemory? = null)

/**
 * The weekly "What I know about you" check: a handful of memories to keep, fix or forget.
 * Picked in this order: ones that seem to contradict another, likely duplicates (the daily
 * upkeep only suggests these; merging is the owner's call), ones added this week, ones that
 * may be out of date, then the ones the agent leans on most. Pinned, archived and recently
 * checked rows are left out.
 */
internal fun weeklyReviewPicks(
    memories: List<AssistantMemory>,
    conflictIds: Set<Int>,
    nowMs: Long,
    duplicates: List<me.rerere.rikkahub.data.repository.DuplicateSuggestion> = emptyList(),
    max: Int = WeeklyMemoryReview.MAX_CARDS,
    /** Rows a failed hypercorrection probe suggests pinning; shown even when checked lately (it is a new question). */
    pinSuggestions: Set<Int> = emptySet(),
): List<ReviewPick> {
    val open = memories.filter { memory ->
        !memory.pinned &&
            !isArchivedMemory(memory.tags) &&
            memory.content.isNotBlank() &&
            (memory.reviewedAt?.let { nowMs - it >= REVIEW_SNOOZE_MS } ?: true)
    }
    val picks = LinkedHashMap<Int, ReviewPick>()
    fun take(rows: List<AssistantMemory>, reason: ReviewReason) {
        rows.forEach { if (picks.size < max && it.id !in picks) picks[it.id] = ReviewPick(it, reason) }
    }
    // M2 - rows a newer value may have replaced come first, shown next to that newer row.
    open.filter { isSuspectStale(it.tags) }.forEach { row ->
        if (picks.size >= max || row.id in picks) return@forEach
        val slot = memorySlotOf(row.tags)
        val newer = slot?.let { s ->
            memories.filter { it.id != row.id && memorySlotOf(it.tags) == s && !isSuspectStale(it.tags) }
                .maxByOrNull { maxOf(it.updatedAt ?: 0L, it.createdAt ?: 0L) }
        }
        picks[row.id] = ReviewPick(row, ReviewReason.OUTDATED, other = newer)
    }
    take(open.filter { it.id in conflictIds }, ReviewReason.CONFLICT)
    take(
        memories.filter { it.id in pinSuggestions && !it.pinned && !isArchivedMemory(it.tags) && it.content.isNotBlank() },
        ReviewReason.PIN,
    )
    val openIds = open.mapTo(HashSet()) { it.id }
    duplicates
        .filter { it.remove.id in openIds && it.keep.id in openIds && it.keep.id !in picks }
        .forEach { suggestion ->
            val row = open.first { it.id == suggestion.remove.id }
            if (picks.size < max && row.id !in picks) {
                picks[row.id] = ReviewPick(row, ReviewReason.DUPLICATE, other = suggestion.keep)
            }
        }
    take(
        open.filter { (it.createdAt ?: 0L) >= nowMs - WeeklyMemoryReview.INTERVAL_MS }
            .sortedByDescending { it.createdAt },
        ReviewReason.NEW,
    )
    take(reviewCandidatesOf(open, nowMs), ReviewReason.STALE)
    take(open.filter { it.usedCount > 0 }.sortedByDescending { it.usedCount }, ReviewReason.USED)
    return picks.values.toList()
}

/** When the weekly review was last finished. */
internal object WeeklyMemoryReview {
    const val INTERVAL_MS = 7L * 24 * 60 * 60 * 1000
    const val MAX_CARDS = 7
    private const val PREFS = "memory_review"
    private const val KEY_DONE_AT = "done_at"

    fun lastDoneMs(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_DONE_AT, 0L)

    fun isDue(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs - lastDoneMs(context) >= INTERVAL_MS

    fun markDone(context: Context, nowMs: Long = System.currentTimeMillis()) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putLong(KEY_DONE_AT, nowMs) }
    }
}

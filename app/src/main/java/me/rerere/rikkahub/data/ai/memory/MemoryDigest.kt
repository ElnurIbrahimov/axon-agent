package me.rerere.rikkahub.data.ai.memory

/**
 * Memory health surfacing: the daily upkeep window folds what used to
 * need the manual "Check conflicts" button (auto-consolidation + a conflict scan per
 * scope), and a WEEKLY digest notification reports the state - only when something needs
 * attention, so a clean store stays quiet. Pure gates live here; the localized text and
 * the actual notification live in ChatService.
 */

/** At most one digest notification per week. */
internal const val MEMORY_DIGEST_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000

/** First run or a week since the last digest. */
internal fun memoryDigestDue(
    lastDigestAtMs: Long,
    now: Long,
    intervalMs: Long = MEMORY_DIGEST_INTERVAL_MS,
): Boolean = lastDigestAtMs <= 0L || now - lastDigestAtMs >= intervalMs

/** Quiet when the store is clean; conflicts alone are worth surfacing. */
internal fun memoryDigestWorthNotifying(reviewCount: Int, conflictCount: Int): Boolean =
    reviewCount > 0 || conflictCount > 0

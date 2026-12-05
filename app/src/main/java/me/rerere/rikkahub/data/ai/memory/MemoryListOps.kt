package me.rerere.rikkahub.data.ai.memory

import me.rerere.rikkahub.data.model.AssistantMemory

/**
 * Phase 9.6 - pure list operations backing the memory screen. Kept dependency-free so the
 * search/sort contract is unit-testable without a ViewModel or an Android runtime.
 */

/**
 * Newest-first ordering: by updatedAt, falling back to createdAt; legacy rows carrying
 * neither timestamp sort after timestamped ones by descending id (insertion order).
 */
internal fun sortMemories(list: List<AssistantMemory>): List<AssistantMemory> =
    list.sortedWith(
        compareByDescending<AssistantMemory> { it.updatedAt ?: it.createdAt ?: Long.MIN_VALUE }
            .thenByDescending { it.id }
    )

/**
 * Search fallback for the memory screen. Token-hit ranking APPROXIMATE
 * parity with the tool/chat lexical fallback (both rank by hit count; the recall pipeline
 * additionally matches word boundaries plus tag/entity words):
 * the old substring-only match missed "car is blue" for "blue car" while the model-facing
 * tool found it. A blank query passes everything through.
 */
internal fun filterMemories(list: List<AssistantMemory>, query: String): List<AssistantMemory> {
    val q = query.trim()
    if (q.isEmpty()) return list
    val tokens = q.lowercase()
        .split(Regex("[^\\p{L}\\p{N}]+"))
        .filter { it.length >= 2 }
        .distinct()
    if (tokens.isEmpty()) return list.filter { it.content.contains(q, ignoreCase = true) }
    return list
        .map { memory -> memory to tokens.count { token -> memory.content.lowercase().contains(token) } }
        .filter { it.second > 0 }
        .sortedWith(
            compareByDescending<Pair<AssistantMemory, Int>> { it.second }
                .thenByDescending { it.first.updatedAt ?: it.first.createdAt ?: Long.MIN_VALUE },
        )
        .map { it.first }
}

/** Rough injected-cost estimate for the header: 4 chars ≈ 1 token. */
internal fun approximateTokens(list: List<AssistantMemory>): Int =
    list.sumOf { it.content.length } / 4

/** Memory SOTA program - a row is a review candidate when it is old, has never been
 *  served, is not pinned, and was not acknowledged within the snooze window. */
internal const val REVIEW_STALE_MS = 180L * 24 * 60 * 60 * 1000

/** Age signal threshold: recalls older than this render "(as of <date>)". */
internal const val MEMORY_AGE_SIGNAL_MS = 30L * 24 * 60 * 60 * 1000

/** Time-bound facts ("appointment on March 5") go stale in days. */
internal const val TIME_BOUND_STALE_MS = 7L * 24 * 60 * 60 * 1000
internal const val REVIEW_SNOOZE_MS = 90L * 24 * 60 * 60 * 1000

/**
 * Memory SOTA program - change digest for the last [windowMs]: rows CREATED inside the
 * window count as new, older rows touched inside it count as updated.
 */
internal fun memoryChangeDigest(
    list: List<AssistantMemory>,
    now: Long,
    windowMs: Long = 7L * 24 * 60 * 60 * 1000,
): Pair<Int, Int> {
    var added = 0
    var updated = 0
    list.forEach { memory ->
        val created = memory.createdAt ?: return@forEach
        val touched = memory.updatedAt ?: created
        if (now - created <= windowMs) {
            added++
        } else if (now - touched <= windowMs) {
            updated++
        }
    }
    return added to updated
}

/**
 * Memory SOTA program - pure review-queue predicate ("is it still true?"): rows older than
 * [staleMs] that were never injected AND are not pinned AND were not acknowledged within
 * [snoozeMs]. Rows without any timestamp are never flagged (nothing to reason from).
 */
internal fun reviewCandidatesOf(
    list: List<AssistantMemory>,
    now: Long,
    staleMs: Long = REVIEW_STALE_MS,
    snoozeMs: Long = REVIEW_SNOOZE_MS,
): List<AssistantMemory> = list.filter { memory ->
    if (memory.pinned) return@filter false
    val stamp = memory.updatedAt ?: memory.createdAt ?: return@filter false
    // Time-bound facts ("appointment on March 5") go stale in days, not
    // months: they join the queue an order of magnitude sooner, served or not.
    val timeBound = looksTimeBound(memory.content) && now - stamp >= TIME_BOUND_STALE_MS
    if (!timeBound) {
        if (memory.usedCount > 0) return@filter false
        if (now - stamp < staleMs) return@filter false
    }
    val reviewed = memory.reviewedAt ?: return@filter true
    now - reviewed >= snoozeMs
}

/**
 * "(as of <date>)" signal for recalls older than [thresholdMs]: a fact
 * from months ago should not read as current truth. Null = fresh (or no timestamp).
 */
internal fun memoryAgeSignalDate(
    memory: AssistantMemory,
    now: Long,
    thresholdMs: Long = MEMORY_AGE_SIGNAL_MS,
): String? {
    val stamp = memory.updatedAt ?: memory.createdAt ?: return null
    if (now - stamp < thresholdMs) return null
    // ISO yyyy-MM-dd: locale-free and what a model reads unambiguously.
    return java.time.Instant.ofEpochMilli(stamp)
        .atZone(java.time.ZoneId.systemDefault())
        .toLocalDate()
        .toString()
}

/**
 * Content smells like a date-bound fact: an explicit year, a month name
 * (May excluded - it is far too common as a verb), or scheduling words.
 */
internal fun looksTimeBound(content: String): Boolean {
    if (Regex("\\b(19|20)\\d{2}\\b").containsMatchIn(content)) return true
    val lower = content.lowercase()
    return listOf(
        "january", "february", "march", "april", "june", "july", "august", "september",
        "october", "november", "december",
        "jan ", "feb ", "mar ", "apr ", "jun ", "jul ", "aug ", "sep ", "oct ", "nov ", "dec ",
        "deadline", "appointment", "tomorrow", "next week", "next month",
    ).any { lower.contains(it) }
}

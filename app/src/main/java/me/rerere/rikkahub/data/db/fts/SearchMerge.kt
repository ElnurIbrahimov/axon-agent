package me.rerere.rikkahub.data.db.fts

import me.rerere.common.crypto.sha256Hex

/**
 * SOTA round - pure helpers behind the hybrid (keyword + semantic) message search.
 * Kept top-level so they are unit-testable without SQLite or a provider.
 */

/**
 * Merge the keyword arm with the semantic arm by reciprocal rank fusion (k=60, same math
 * as the memory-side fusion): a hit ranked highly by EITHER arm competes on equal footing,
 * so a perfect semantic hit is no longer trapped below every keyword hit. Hits found only
 * by the semantic arm keep the [MessageSearchResult.semanticOnly] flag. Date sorts re-order
 * everything, matching what the SQL arm does today.
 */
internal fun mergeSearchResults(
    ftsResults: List<MessageSearchResult>,
    semanticOrdered: List<MessageSearchResult>,
    sort: MessageSearchSort,
): List<MessageSearchResult> {
    // The page keys its rows by chat and message; a repeated pair would crash the list.
    if (semanticOrdered.isEmpty()) return ftsResults.distinctBy { it.conversationId to it.messageId }
    val ftsIds = ftsResults.mapTo(HashSet()) { it.messageId }
    val rrfK = 60.0
    val fusedById = HashMap<String, Double>(ftsResults.size + semanticOrdered.size)
    ftsResults.forEachIndexed { rank, r ->
        fusedById[r.messageId] = (fusedById[r.messageId] ?: 0.0) + 1.0 / (rrfK + rank)
    }
    semanticOrdered.forEachIndexed { rank, r ->
        fusedById[r.messageId] = (fusedById[r.messageId] ?: 0.0) + 1.0 / (rrfK + rank)
    }
    val merged = (ftsResults + semanticOrdered.filter { it.messageId !in ftsIds }.map { it.copy(semanticOnly = true) })
        .distinctBy { it.messageId }
        .sortedByDescending { fusedById[it.messageId] ?: 0.0 }
    return when (sort) {
        MessageSearchSort.RELEVANCE -> merged
        MessageSearchSort.NEWEST_FIRST -> merged.sortedByDescending { it.updateAt }
        MessageSearchSort.OLDEST_FIRST -> merged.sortedBy { it.updateAt }
    }
}

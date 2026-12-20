package me.rerere.rikkahub.testsupport.memory

import me.rerere.rikkahub.data.db.entity.MemoryEntity

/**
 * MemoryDAO's two bounded reads as their SQL runs them, over a list: the in-memory fake DAOs share
 * these instead of each keeping a copy (B3 review minor). Pinned first, then newest by
 * COALESCE(updated_at, created_at, 0), then by id, as the SQL orders.
 */
internal object MemoryDaoQueries {

    private val pinnedThenNewest = compareByDescending<MemoryEntity> { it.pinned }
        .thenByDescending { it.updatedAt ?: it.createdAt ?: 0L }
        .thenByDescending { it.id }

    /** MemoryDAO.rankingRows: every row of the pool, with [model]'s vector on its [cap] pinned and newest only. */
    fun rankingRows(rows: List<MemoryEntity>, assistantId: String, model: String, cap: Int): List<MemoryEntity> {
        val pool = rows.filter { it.assistantId == assistantId }
        val kept = pool.filter { it.embeddingModel == model && it.embedding != null }
            .sortedWith(pinnedThenNewest)
            .take(cap)
            .mapTo(HashSet()) { it.id }
        return pool.map { if (it.id in kept) it else it.copy(embedding = null) }
    }

    /** MemoryDAO.recallScan: the [limit] pinned and newest rows, with a vector only when [model] made it. */
    fun recallScan(rows: List<MemoryEntity>, assistantId: String, model: String?, limit: Int): List<MemoryEntity> =
        rows.filter { it.assistantId == assistantId }
            .sortedWith(pinnedThenNewest)
            .take(limit)
            .map { if (model != null && it.embeddingModel == model) it else it.copy(embedding = null) }
}

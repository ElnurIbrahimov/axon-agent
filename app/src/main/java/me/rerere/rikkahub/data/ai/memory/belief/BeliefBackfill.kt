package me.rerere.rikkahub.data.ai.memory.belief

import kotlinx.coroutines.yield
import me.rerere.rikkahub.data.ai.memory.isArchivedMemory
import me.rerere.rikkahub.data.db.dao.BeliefDao
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.repository.MemoryRepository

/**
 * Plan 1.4 - the nightly belief backfill: every memory without a belief gets a default one from
 * its tags ([BeliefDefaults], stored with backfilled = true). Idempotent: rows that have a
 * belief, archived rows and the profile rows are skipped, and an insert never overwrites.
 */
object BeliefBackfill {

    /** Rows inserted per statement. */
    const val BATCH = 200

    /** Returns how many beliefs were written. */
    suspend fun run(beliefDao: BeliefDao, memoryDao: MemoryDAO, nowMs: Long): Int {
        val have = beliefDao.beliefMemoryIds().toHashSet()
        val missing = memoryDao.decayRows(MemoryRepository.PROFILE_SCOPE_PREFIX + "%")
            .filter { it.id !in have && !isArchivedMemory(it.tags) }
        if (missing.isEmpty()) return 0
        // Evidence can come before a belief (a merge into a row not backfilled yet): count it.
        val withEvidence = beliefDao.evidenceMemoryIds().toHashSet()
        var written = 0
        for (batch in missing.chunked(BATCH)) {
            val rows = batch.map { row ->
                BeliefDefaults.of(row.id, row.tags, row.pinned, row.reviewedAt, row.content).toBackfillRow(nowMs)
            }
            val results = beliefDao.insertBeliefsIfAbsent(rows)
            results.forEachIndexed { i, rowId ->
                if (rowId == -1L) return@forEachIndexed
                written++
                val memoryId = rows[i].memoryId
                if (memoryId in withEvidence) recomputeBelief(beliefDao, memoryId, nowMs)
            }
            yield()
        }
        return written
    }
}

package me.rerere.rikkahub.data.db.dao

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.rikkahub.data.db.entity.ResearchRunEntity

/** In-memory [ResearchRunDao] for JVM unit tests — no Room, no instrumentation. */
class FakeResearchRunDao : ResearchRunDao {

    private val rows = linkedMapOf<String, ResearchRunEntity>()

    override suspend fun insert(run: ResearchRunEntity) {
        rows[run.id] = run
    }

    override suspend fun update(run: ResearchRunEntity) {
        rows[run.id] = run
    }

    override suspend fun getById(id: String): ResearchRunEntity? = rows[id]

    override fun observe(id: String): Flow<ResearchRunEntity?> =
        MutableStateFlow(rows[id])

    override suspend fun recent(limit: Int): List<ResearchRunEntity> =
        rows.values.toList().takeLast(limit)

    override fun observeRecent(limit: Int): Flow<List<ResearchRunEntity>> =
        MutableStateFlow(rows.values.toList())

    override suspend fun updateStage(id: String, stage: String, updatedAt: Long) {
        rows[id]?.let { rows[id] = it.copy(stage = stage, updatedAt = updatedAt) }
    }

    override suspend fun delete(id: String) {
        rows.remove(id)
    }

    override suspend fun deleteFinishedBefore(cutoff: Long) {
        val iterator = rows.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.status != ResearchRunEntity.STATUS_RUNNING && entry.value.updatedAt < cutoff) {
                iterator.remove()
            }
        }
    }

    override suspend fun pausedRunIds(since: Long): List<String> =
        rows.values.filter { it.status == ResearchRunEntity.STATUS_RUNNING && it.stage == "paused" && it.updatedAt >= since }.map { it.id }

    override suspend fun markRunningInterrupted(now: Long, keep: List<String>) {
        for ((key, row) in rows.toList()) {
            if (row.status == ResearchRunEntity.STATUS_RUNNING && row.id !in keep) {
                rows[key] = row.copy(status = "failed", error = "interrupted", updatedAt = now)
            }
        }
    }

    override suspend fun deleteStaleRunning(cutoff: Long) {
        val iterator = rows.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.status == ResearchRunEntity.STATUS_RUNNING && entry.value.updatedAt < cutoff) {
                iterator.remove()
            }
        }
    }

    fun snapshot(): List<ResearchRunEntity> = rows.values.toList()
    override suspend fun countCreatedBetween(startMs: Long, endMs: Long): Int = rows.values.count { it.createdAt >= startMs && it.createdAt < endMs }

    override suspend fun deleteForConversation(conversationId: String) {
        rows.entries.removeAll { it.value.conversationId == conversationId }
    }

    /** The fake has no conversations table; tests of the purge use the real database. */
    override suspend fun deleteForIncognitoConversations(): Int = 0

    // audit-2026-10-23 2.3 - merge-import surface.
    override suspend fun insertAll(runs: List<ResearchRunEntity>) {
        runs.forEach { rows[it.id] = it }
    }

    override suspend fun forConversation(conversationId: String): List<ResearchRunEntity> =
        rows.values.filter { it.conversationId == conversationId }.sortedBy { it.createdAt }
}

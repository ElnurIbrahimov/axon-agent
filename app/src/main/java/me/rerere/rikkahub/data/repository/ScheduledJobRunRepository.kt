package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.db.dao.ScheduledJobRunDao
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity

class ScheduledJobRunRepository(private val dao: ScheduledJobRunDao) {
    suspend fun getRecent(jobId: String, limit: Int) = dao.getRecent(jobId, limit)
    fun observeRecent(jobId: String, limit: Int) = dao.observeRecent(jobId, limit)

    /** The start of each job's newest real run, manual runs included ([ScheduledJobRunDao.observeLastRealRuns]). */
    fun observeLastRealRuns() = dao.observeLastRealRuns()
    suspend fun getById(id: String) = dao.getById(id)
    suspend fun getStranded(cutoffMs: Long) = dao.getStranded(cutoffMs)
    suspend fun insert(row: ScheduledJobRunEntity) = dao.insert(row)
    suspend fun update(row: ScheduledJobRunEntity) = dao.update(row)
    suspend fun trim(jobId: String, keep: Int) = dao.trim(jobId, keep)
    suspend fun deleteAllForJob(jobId: String) = dao.deleteAllForJob(jobId)
    suspend fun getMostRecent(jobId: String) = dao.getMostRecent(jobId)
    suspend fun getForSlot(jobId: String, slotMs: Long) = dao.getForSlot(jobId, slotMs)
    suspend fun latestSkippedSlotMs(jobId: String) = dao.latestSkippedSlotMs(jobId)
    suspend fun countSuccessful(jobId: String) = dao.countSuccessful(jobId)

    /**
     * Close a run whose parked approval expired. Kept here rather than
     * exposing the DAO to the worker: the callers hold the repository.
     */
    suspend fun expireAwaitingApproval(runId: String, resolvedAtMs: Long) =
        dao.expireAwaitingApproval(runId, resolvedAtMs)

    /** Close a run whose parked approval he denied ([ScheduledJobRunDao.denyAwaitingApproval]). */
    suspend fun denyAwaitingApproval(runId: String, resolvedAtMs: Long) =
        dao.denyAwaitingApproval(runId, resolvedAtMs)

    /** Runs started since [sinceMs] (daily-cap enforcement). */
    suspend fun countStartedSince(jobId: String, sinceMs: Long) = dao.countStartedSince(jobId, sinceMs)
    suspend fun countRealRunsSince(sinceMs: Long) = dao.countRealRunsSince(sinceMs)
}

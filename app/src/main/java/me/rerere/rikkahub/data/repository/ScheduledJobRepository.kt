package me.rerere.rikkahub.data.repository

import android.util.Log
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.dao.PinnedGrantDao
import me.rerere.rikkahub.data.db.dao.ScheduledJobDao
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.pins.PinnedGrantRepository
import me.rerere.rikkahub.data.pins.jobContentHash
import me.rerere.rikkahub.utils.escapeLikeWildcards

/**
 * Scheduled jobs. Every write that changes what a job does or when it runs (its content hash)
 * revokes the job's pinned approvals, whoever made the edit: the job screen, edit_job, the ask
 * switch. Deleting a job deletes its pins. The hash check when a job fires is the second line.
 */
class ScheduledJobRepository(
    private val dao: ScheduledJobDao,
    private val pinDao: PinnedGrantDao,
) {
    suspend fun getAll(): List<ScheduledJobEntity> = dao.getAll()
    fun observeAll(): Flow<List<ScheduledJobEntity>> = dao.observeAll()
    suspend fun getById(id: String): ScheduledJobEntity? = dao.getById(id)
    fun observeById(id: String): Flow<ScheduledJobEntity?> = dao.observeById(id)
    suspend fun getEnabled(): List<ScheduledJobEntity> = dao.getEnabled()

    suspend fun upsert(job: ScheduledJobEntity) {
        voidPinsIfEdited(job)
        dao.upsert(job)
    }

    suspend fun update(job: ScheduledJobEntity) {
        voidPinsIfEdited(job)
        dao.update(job)
    }

    private suspend fun voidPinsIfEdited(job: ScheduledJobEntity) {
        val before = dao.getById(job.id) ?: return
        if (jobContentHash(before) == jobContentHash(job)) return
        val voided = pinDao.deleteForOwner(PinnedGrantRepository.OWNER_JOB, job.id)
        if (voided > 0) Log.i(TAG, "job ${job.id} edited: $voided pinned approval(s) revoked")
    }

    /** Worker-owned columns only; never a full-row write from a stale
     *  snapshot (that reverted a disable/rename/prompt edit made while the run was going). */
    suspend fun applyRunOutcome(id: String, lastRunAtMs: Long, runsSoFar: Int, disable: Boolean) =
        dao.applyRunOutcome(id, lastRunAtMs, runsSoFar, disable)

    /** Column-scoped re-arm. */
    suspend fun setNextRunAtMs(id: String, nextRunAtMs: Long?) =
        dao.setNextRunAtMs(id, nextRunAtMs)

    /**
     * Column-scoped on/off. Whether a job is on is not part of its content hash, so turning it
     * off or on keeps its pinned approvals, as a pause always has.
     */
    suspend fun setEnabled(id: String, enabled: Boolean) = dao.setEnabled(id, enabled)

    suspend fun deleteById(id: String) {
        pinDao.deleteForOwner(PinnedGrantRepository.OWNER_JOB, id)
        dao.deleteById(id)
    }

    suspend fun listFiltered(tag: String?, mode: String?, enabled: Boolean?): List<ScheduledJobEntity> =
        dao.listFiltered(tag?.let(::escapeLikeWildcards), mode, enabled)

    /** Brief round - search arm for the unified search page (name/prompt/description/tags). */
    suspend fun search(query: String, limit: Int = 30): List<ScheduledJobEntity> =
        dao.search(escapeLikeWildcards(query), limit)

    private companion object {
        const val TAG = "ScheduledJobRepository"
    }
}

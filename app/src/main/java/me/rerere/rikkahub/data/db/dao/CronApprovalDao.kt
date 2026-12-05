package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.CronApprovalEntity

/** Parked cron approvals (see [CronApprovalEntity]). */
@Dao
interface CronApprovalDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(approval: CronApprovalEntity)

    @Query("SELECT * FROM cron_approvals WHERE id = :id")
    suspend fun getById(id: String): CronApprovalEntity?

    @Query("SELECT COUNT(*) FROM cron_approvals WHERE jobId = :jobId AND status = 'parked'")
    suspend fun parkedCountForJob(jobId: String): Int

    /** Calls he approved once for [jobId]: the pin candidates of its "Allowed while you're away". */
    @Query("SELECT * FROM cron_approvals WHERE jobId = :jobId AND status = 'approved' ORDER BY createdAtMs DESC")
    suspend fun approvedForJob(jobId: String): List<CronApprovalEntity>

    @Query("SELECT * FROM cron_approvals WHERE status = 'parked' ORDER BY createdAtMs DESC")
    fun allParked(): Flow<List<CronApprovalEntity>>

    @Query("UPDATE cron_approvals SET status = :status, resolvedAtMs = :resolvedAtMs WHERE id = :id")
    suspend fun setStatus(id: String, status: String, resolvedAtMs: Long)

    /**
     * A parked approval had no expiry: the row stayed `parked`
     * forever, its notification stayed in the shade, and the job could not be reasoned about
     * ("is this still waiting or forgotten?"). Anything older than the TTL is retired.
     */
    @Query(
        "UPDATE cron_approvals SET status = 'expired', resolvedAtMs = :resolvedAtMs " +
            "WHERE status = 'parked' AND createdAtMs < :cutoffMs",
    )
    suspend fun expireParkedBefore(cutoffMs: Long, resolvedAtMs: Long): Int

    /**
     * The rows [expireParkedBefore] is about to retire, read first so the
     * run rows they point at can be closed in the same sweep. Expiring only the approval left the
     * run stuck at `awaiting_approval` with finishedAtMs set: the stranded-run sweep does not
     * match a finished row, and boot recovery then relabelled it `process_lost` - the wrong cause.
     */
    @Query("SELECT * FROM cron_approvals WHERE status = 'parked' AND createdAtMs < :cutoffMs")
    suspend fun parkedBefore(cutoffMs: Long): List<CronApprovalEntity>

    /** Purge a deleted chat's derived rows. */
    @Query("DELETE FROM cron_approvals WHERE conversationId = :conversationId")
    suspend fun deleteForConversation(conversationId: String)
}

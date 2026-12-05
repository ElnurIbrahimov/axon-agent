package me.rerere.rikkahub.workflow.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface WorkflowRunDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: WorkflowRunEntity): Long

    @Query("""
        SELECT * FROM workflow_runs
        WHERE workflowId = :workflowId
        ORDER BY firedAtMs DESC
        LIMIT :limit
    """)
    suspend fun lastN(workflowId: String, limit: Int): List<WorkflowRunEntity>

    /**
     * Trim the rows for [workflowId] after every fire to keep history bounded: the newest
     * [keep] rows stay, and so do the newest [keep] real runs (anything not SKIPPED_*) even when
     * they are older. A noisy trigger in cooldown writes a skip row per event; trimming to the
     * newest [keep] alone pushed the last real run out, and the cooldown gate
     * ([lastActualFireAtMs]) then read "never ran" and let the next event fire. At most
     * 2 x [keep] rows remain.
     */
    @Query("""
        DELETE FROM workflow_runs
        WHERE workflowId = :workflowId
          AND rowId NOT IN (
            SELECT rowId FROM workflow_runs
            WHERE workflowId = :workflowId
            ORDER BY firedAtMs DESC
            LIMIT :keep
          )
          AND (status LIKE 'SKIPPED%' OR rowId NOT IN (
            SELECT rowId FROM workflow_runs
            WHERE workflowId = :workflowId AND status NOT LIKE 'SKIPPED%'
            ORDER BY firedAtMs DESC
            LIMIT :keep
          ))
    """)
    suspend fun trim(workflowId: String, keep: Int)

    @Query("DELETE FROM workflow_runs WHERE workflowId = :workflowId")
    suspend fun deleteAllFor(workflowId: String): Int

    /**
     * Finish a run row that was inserted as RUNNING at fire start.
     * Updating by rowId (not firedAtMs) keeps a replay's row separate from the original.
     */
    @Query(
        """
        UPDATE workflow_runs
        SET status = :status, durationMs = :durationMs, errorMessage = :errorMessage
        WHERE rowId = :rowId
        """,
    )
    suspend fun updateOutcome(
        rowId: Long,
        status: String,
        durationMs: Long,
        errorMessage: String?,
    ): Int

    /**
     * Boot sweep: rows left RUNNING by a killed process are marked
     * failed with a process_lost reason. They were invisible before (no terminal row at all).
     */
    @Query(
        """
        UPDATE workflow_runs
        SET status = :status, errorMessage = :errorMessage
        WHERE status = 'RUNNING'
        """,
    )
    suspend fun failAllRunning(status: String, errorMessage: String): Int

    /** Phase 3 - closes one RUNNING row (a run that died inside a step that may have run). */
    @Query("UPDATE workflow_runs SET status = :status, errorMessage = :errorMessage WHERE rowId = :rowId AND status = 'RUNNING'")
    suspend fun failRunning(rowId: Long, status: String, errorMessage: String): Int

    @Query("SELECT COUNT(*) FROM workflow_runs WHERE rowId = :rowId AND status = 'RUNNING'")
    suspend fun countRunning(rowId: Long): Int

    /** Phase 3 - the boot sweep, leaving the rows about to be resumed alone. */
    @Query("UPDATE workflow_runs SET status = :status, errorMessage = :errorMessage WHERE status = 'RUNNING' AND rowId NOT IN (:keep)")
    suspend fun failAllRunningExcept(status: String, errorMessage: String, keep: List<Long>): Int


    /**
     * Most-recent firedAtMs of an actual fire (SUCCESS or FAILED) — excludes the SKIPPED_*
     * statuses. Used by the cooldown gate so that a tap during cooldown doesn't push the
     * cooldown window forward (the projected `lastRunAtMs` column on the workflow row is
     * updated for every attempt and is therefore unsuitable for cooldown gating).
     */
    @Query("SELECT firedAtMs FROM workflow_runs WHERE workflowId = :workflowId AND status IN ('SUCCESS', 'FAILED') ORDER BY firedAtMs DESC LIMIT 1")
    suspend fun lastActualFireAtMs(workflowId: String): Long?

    /** Fires of ANY workflow since [sinceMs] that were not skipped, for the global daily cap. */
    @Query("SELECT COUNT(*) FROM workflow_runs WHERE firedAtMs >= :sinceMs AND status NOT LIKE 'SKIPPED%'")
    suspend fun countRealRunsSince(sinceMs: Long): Int
}

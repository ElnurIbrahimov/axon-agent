package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity

@Dao
interface ScheduledJobRunDao {
    /** The TTL sweep needs the fire's slot to find the ledger row it
     *  opened (ledger domain_id is "jobId:scheduledAtMs"). */
    @Query("SELECT * FROM scheduled_job_runs WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ScheduledJobRunEntity?

    @Query("SELECT * FROM scheduled_job_runs WHERE jobId = :jobId ORDER BY startedAtMs DESC LIMIT :limit")
    suspend fun getRecent(jobId: String, limit: Int): List<ScheduledJobRunEntity>

    /** Live [getRecent] for the job screen: a run shows up as it starts and again as it ends. */
    @Query("SELECT * FROM scheduled_job_runs WHERE jobId = :jobId ORDER BY startedAtMs DESC LIMIT :limit")
    fun observeRecent(jobId: String, limit: Int): Flow<List<ScheduledJobRunEntity>>

    /**
     * When each job last really started a run, manual runs included: the newest startedAtMs per
     * job, leaving out the skips and suppressed duplicates [countRealRunsSince] leaves out. A
     * manual run never moves the job's lastRunAtMs (on a one-time job that would mean "done"), so
     * the jobs screens read this to say when a job last fired.
     */
    @Query(
        "SELECT jobId, MAX(startedAtMs) AS startedAtMs FROM scheduled_job_runs " +
            "WHERE outcome NOT IN ('concurrent_skip', 'skipped_catchup', 'skipped_daily_cap', 'skipped_quiet', " +
            "'skipped_paused', 'skipped_cap', 'process_killed_replay') GROUP BY jobId",
    )
    fun observeLastRealRuns(): Flow<List<JobLastRun>>

    /** SOTA plan 1.1 - timeline substrate: recent scheduled-job runs across all jobs. */
    @Query("SELECT * FROM scheduled_job_runs ORDER BY startedAtMs DESC LIMIT :limit")
    suspend fun recentAll(limit: Int): List<ScheduledJobRunEntity>

    /** [cutoffMs] is a TIMESTAMP: rows started before it count
     *  as stranded (the old name said "staleness", i.e. a duration, which it never was). */
    @Query("SELECT * FROM scheduled_job_runs WHERE finishedAtMs IS NULL AND startedAtMs < :cutoffMs")
    suspend fun getStranded(cutoffMs: Long): List<ScheduledJobRunEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(row: ScheduledJobRunEntity)

    @Update
    suspend fun update(row: ScheduledJobRunEntity)

    /**
     * Close a run row whose parked approval expired.
     *
     * A terminal, honest outcome in one statement, and only when the row is still awaiting: a run
     * that was resolved by the user in the meantime must not be relabelled by the sweeper. The
     * previous state (`awaiting_approval` with finishedAtMs set) matched neither the stranded-run
     * sweep nor the awaiting filter, so the UI showed "waiting for approval" forever and boot
     * recovery eventually called it `process_lost`.
     *
     * A row that names a read the run refused as not present ("…; not_present: <read>: …", written
     * by cronRunEnd at the park) keeps it, with the expiry appended, and ends `failed`, so the
     * failure notification tells him the job needs a read pin; any other ends `approval_expired`.
     * The row keeps 500 characters, the appended note included.
     */
    @Query(
        "UPDATE scheduled_job_runs SET " +
            "outcome = CASE WHEN instr(coalesce(errorMessage, ''), 'not_present: ') > 0 " +
            "THEN 'failed' ELSE 'approval_expired' END, " +
            "finishedAtMs = :resolvedAtMs, " +
            "errorMessage = substr(CASE WHEN instr(coalesce(errorMessage, ''), 'not_present: ') > 0 " +
            "THEN errorMessage || '; the parked approval expired before it was answered' " +
            "ELSE 'the parked approval expired before it was answered' END, 1, 500) " +
            "WHERE id = :runId AND outcome = 'awaiting_approval'",
    )
    suspend fun expireAwaitingApproval(runId: String, resolvedAtMs: Long): Int

    /**
     * Close a run row whose parked approval he denied, as [expireAwaitingApproval] does for an
     * expiry: only while it still waits; a row that names a read refused as not present keeps it and
     * ends `failed` (the failure notification names the read pin), any other ends `approval_denied`.
     */
    @Query(
        "UPDATE scheduled_job_runs SET " +
            "outcome = CASE WHEN instr(coalesce(errorMessage, ''), 'not_present: ') > 0 " +
            "THEN 'failed' ELSE 'approval_denied' END, " +
            "finishedAtMs = :resolvedAtMs, " +
            "errorMessage = substr(CASE WHEN instr(coalesce(errorMessage, ''), 'not_present: ') > 0 " +
            "THEN errorMessage || '; he denied the parked approval' " +
            "ELSE 'he denied the parked approval' END, 1, 500) " +
            "WHERE id = :runId AND outcome = 'awaiting_approval'",
    )
    suspend fun denyAwaitingApproval(runId: String, resolvedAtMs: Long): Int

    /**
     * Trim history for a single job, retaining the [keep] most-recent successful rows and the
     * [keep] most-recent rows of every other outcome (both by startedAtMs). Runs at the end of
     * every fire so growth stays bounded, at no more than 2 * [keep] rows per job.
     *
     * The success bucket is separate because [countSuccessful] is what max_runs is enforced
     * against. A single newest-N window shared with failures meant a job that failed often
     * pushed its own successes out of history, so countSuccessful undercounted and a job with
     * max_runs set could never reach it and fired forever.
     */
    @Query(
        "DELETE FROM scheduled_job_runs WHERE jobId = :jobId " +
            "AND id NOT IN (SELECT id FROM scheduled_job_runs WHERE jobId = :jobId " +
            "AND outcome = 'success' ORDER BY startedAtMs DESC LIMIT :keep) " +
            "AND id NOT IN (SELECT id FROM scheduled_job_runs WHERE jobId = :jobId " +
            "AND outcome <> 'success' ORDER BY startedAtMs DESC LIMIT :keep)"
    )
    suspend fun trim(jobId: String, keep: Int)

    @Query("DELETE FROM scheduled_job_runs WHERE jobId = :jobId")
    suspend fun deleteAllForJob(jobId: String)

    /**
     * The newest slot a deliberate skip left (quiet hours, a pause, a cap, a boot catch-up skip, a
     * collision with a running twin): those write their row without moving lastRunAtMs, and boot
     * catch-up starts after them. A run cut off by a reboot (cancelled, process_killed_replay) may
     * fire again, and a manual run is no scheduled window, so neither counts.
     */
    @Query(
        "SELECT MAX(scheduledAtMs) FROM scheduled_job_runs WHERE jobId = :jobId " +
            "AND outcome IN ('skipped_quiet', 'skipped_paused', 'skipped_catchup', 'skipped_cap', " +
            "'skipped_daily_cap', 'concurrent_skip')",
    )
    suspend fun latestSkippedSlotMs(jobId: String): Long?

    /** Every row a job has for one slot, newest first: the replay guard's slot-exact read. */
    @Query("SELECT * FROM scheduled_job_runs WHERE jobId = :jobId AND scheduledAtMs = :slotMs ORDER BY startedAtMs DESC")
    suspend fun getForSlot(jobId: String, slotMs: Long): List<ScheduledJobRunEntity>

    /** Most-recent run row for a job, or null if none exists. Used for replay-idempotency check. */
    @Query("SELECT * FROM scheduled_job_runs WHERE jobId = :jobId ORDER BY startedAtMs DESC LIMIT 1")
    suspend fun getMostRecent(jobId: String): ScheduledJobRunEntity?

    /**
     * Runs STARTED since [sinceMs] (any outcome: a capped day
     * counts every fire that actually began, including failed/timed-out ones that cost money).
     *
     * EXCEPT the skips, which never began. Every skip path inserts its
     * row with `startedAtMs = now`, so a job that collided with its own running twin a few times
     * burned its whole daily cap without executing anything, then refused to run for the rest of
     * the day. The cap must count fires that actually started.
     */
    @Query(
        "SELECT COUNT(*) FROM scheduled_job_runs WHERE jobId = :jobId AND startedAtMs >= :sinceMs " +
            "AND outcome NOT IN ('concurrent_skip', 'skipped_catchup', 'skipped_daily_cap', 'skipped_quiet', " +
            "'skipped_paused', 'skipped_cap')",
    )
    suspend fun countStartedSince(jobId: String, sinceMs: Long): Int

    /**
     * Runs of ANY job that really began since [sinceMs], for the global daily cap: the skips and
     * the suppressed duplicates never ran, so they do not count.
     */
    @Query(
        "SELECT COUNT(*) FROM scheduled_job_runs WHERE startedAtMs >= :sinceMs " +
            "AND outcome NOT IN ('concurrent_skip', 'skipped_catchup', 'skipped_daily_cap', 'skipped_quiet', " +
            "'skipped_paused', 'skipped_cap', 'process_killed_replay')",
    )
    suspend fun countRealRunsSince(sinceMs: Long): Int

    /**
     * Count of FINISHED rows with outcome='success' for a job.
     * Used as the authoritative source of max_runs progress — immune to the replay race
     * because the row is inserted optimistically and updated atomically before we read.
     * `finishedAtMs IS NOT NULL` excludes the optimistic insert
     * itself — a process killed mid-run used to count that unfinished row toward max_runs
     * for up to 30 minutes (until the sweep), permanently disabling a capped job early.
     */
    @Query(
        "SELECT COUNT(*) FROM scheduled_job_runs WHERE jobId = :jobId AND outcome = 'success' " +
            "AND finishedAtMs IS NOT NULL"
    )
    suspend fun countSuccessful(jobId: String): Int

    /** D-9 program Phase 9 - scheduled-job runs started in [startMs, endMs) for the recap. */
    @Query("SELECT COUNT(*) FROM scheduled_job_runs WHERE startedAtMs >= :startMs AND startedAtMs < :endMs")
    suspend fun countStartedBetween(startMs: Long, endMs: Long): Int

    /** Run history outlives a deleted conversation (health line, daily cap); only the link goes. */
    @Query("UPDATE scheduled_job_runs SET conversationId = NULL WHERE conversationId = :conversationId")
    suspend fun clearConversation(conversationId: String)

    /** What happened to a run's Telegram delivery (TelegramOwnerDelivery); never its outcome. */
    @Query("UPDATE scheduled_job_runs SET delivery = :delivery WHERE id = :id")
    suspend fun setDelivery(id: String, delivery: String)

    /**
     * Job answers sent to his Telegram chat since [sinceMs], for the daily delivery cap: counted
     * by when the run finished (when it delivered), so a run started before midnight counts today.
     */
    @Query("SELECT COUNT(*) FROM scheduled_job_runs WHERE delivery = 'sent' AND finishedAtMs >= :sinceMs")
    suspend fun countDeliveredSince(sinceMs: Long): Int
}

/** Projection for [ScheduledJobRunDao.observeLastRealRuns]: a job and the start of its newest real run. */
data class JobLastRun(val jobId: String, val startedAtMs: Long)

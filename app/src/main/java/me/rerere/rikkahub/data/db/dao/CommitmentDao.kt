package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.CommitmentEntity

/** SOTA plan 2.2 - commitment ledger access. Due rows first, then undated, newest first. */
@Dao
interface CommitmentDao {

    @Query(
        "SELECT * FROM commitment ORDER BY " +
            "CASE WHEN due_at IS NULL THEN 1 ELSE 0 END, due_at ASC, created_at DESC"
    )
    fun allFlow(): Flow<List<CommitmentEntity>>

    @Query(
        "SELECT * FROM commitment WHERE status = 'open' ORDER BY " +
            "CASE WHEN due_at IS NULL THEN 1 ELSE 0 END, due_at ASC, created_at DESC"
    )
    fun openFlow(): Flow<List<CommitmentEntity>>

    @Query("SELECT COUNT(*) FROM commitment WHERE status = 'open'")
    fun openCountFlow(): Flow<Int>

    // One-shot read for extraction-time reconciliation (open + snoozed are the
    // live ledger; done/dropped are history and a re-promise should insert fresh).
    @Query("SELECT * FROM commitment WHERE status IN ('open', 'snoozed')")
    suspend fun activeOnce(): List<CommitmentEntity>

    /** Rows the owner marked done or dropped since [since] (the nightly pass must not reopen them). */
    @Query("SELECT * FROM commitment WHERE status IN ('done', 'dropped') AND updated_at >= :since")
    suspend fun closedSince(since: Long): List<CommitmentEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: CommitmentEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(rows: List<CommitmentEntity>)

    /**
     * Extraction's merge of a promise said again into its row: its text only while the row's text
     * is still the one extraction read ([snapshotText]; any edit of his since then stands), a due
     * time the row lacks and a missing source, and only while the row is still open. He may have tapped Done,
     * Drop or Snooze, or deleted the row, since extraction read it; those stand. Rows changed.
     */
    @Query(
        "UPDATE commitment SET text = CASE WHEN text = :snapshotText THEN :text ELSE text END, " +
            "due_at = COALESCE(due_at, :dueAt), " +
            "source_conversation_id = COALESCE(source_conversation_id, :source), updated_at = :updatedAt " +
            "WHERE id = :id AND status = 'open'"
    )
    suspend fun mergeExtracted(id: String, snapshotText: String, text: String, dueAt: Long?, source: String?, updatedAt: Long): Int

    @Query("UPDATE commitment SET status = :status, updated_at = :updatedAt WHERE id = :id")
    suspend fun setStatus(id: String, status: String, updatedAt: Long): Int

    @Query("UPDATE commitment SET due_at = :dueAt, status = :status, updated_at = :updatedAt WHERE id = :id")
    suspend fun setDue(id: String, dueAt: Long?, status: String, updatedAt: Long): Int

    @Query("DELETE FROM commitment WHERE id = :id")
    suspend fun deleteById(id: String): Int

    @Query("SELECT * FROM commitment WHERE id = :id")
    suspend fun get(id: String): CommitmentEntity?

    /** Open and snoozed rows due in (from, to]: boot and the hourly pass arm their alarms again. */
    @Query("SELECT * FROM commitment WHERE status IN ('open', 'snoozed') AND due_at IS NOT NULL AND due_at > :from AND due_at <= :to")
    suspend fun activeDueBetween(from: Long, to: Long): List<CommitmentEntity>

    /**
     * Phase 8 (2026-10-10 program) - open rows due within [windowEnd] that haven't been
     * nudged inside the quiet window. The worker re-filters in [nudgeCandidates]; the SQL
     * just bounds the read.
     */
    @Query(
        "SELECT * FROM commitment WHERE status = 'open' AND due_at IS NOT NULL AND " +
            "due_at <= :windowEnd AND (nudged_at IS NULL OR nudged_at < :quietSince) " +
            "ORDER BY due_at ASC"
    )
    suspend fun dueForNudge(windowEnd: Long, quietSince: Long): List<CommitmentEntity>

    @Query("UPDATE commitment SET nudged_at = :at, updated_at = :at WHERE id IN (:ids)")
    suspend fun markNudged(ids: List<String>, at: Long)

    /**
     * Snoozed rows whose snooze time has passed return to
     * open (the entity contract). Called before selection in the nudge pass and when the
     * ledger UI opens, so a snoozed row is never lost from the open list.
     */
    @Query(
        "UPDATE commitment SET status = 'open', updated_at = :now " +
            "WHERE status = 'snoozed' AND due_at IS NOT NULL AND due_at <= :now"
    )
    suspend fun reopenDueSnoozes(now: Long): Int

    /** D-9 program Phase 9 - commitments marked done in [startMs, endMs) (updated_at is the close time). */
    @Query("SELECT COUNT(*) FROM commitment WHERE status = 'done' AND updated_at >= :startMs AND updated_at < :endMs")
    suspend fun countDoneBetween(startMs: Long, endMs: Long): Int
}

package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity

/**
 * Board access.
 *
 * The conditional `WHERE status IN (...)` clauses are the concurrency guard, not decoration: two
 * members can be woken in the same round, and a claim that is decided in Kotlin from a stale read
 * would let both of them win. The mutation returns the row count so the store can tell "claimed"
 * from "somebody got there first" without a second read.
 */
@Dao
interface RoomTaskDao {

    @Query(
        "SELECT * FROM room_tasks WHERE conversation_id = :conversationId " +
            "ORDER BY CASE WHEN status IN ('done', 'dropped') THEN 1 ELSE 0 END, " +
            "created_at_ms ASC",
    )
    fun boardFlow(conversationId: String): Flow<List<RoomTaskEntity>>

    @Query(
        "SELECT * FROM room_tasks WHERE conversation_id = :conversationId " +
            "ORDER BY CASE WHEN status IN ('done', 'dropped') THEN 1 ELSE 0 END, " +
            "created_at_ms ASC",
    )
    suspend fun boardOnce(conversationId: String): List<RoomTaskEntity>

    @Query("SELECT * FROM room_tasks WHERE id = :id")
    suspend fun byId(id: String): RoomTaskEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: RoomTaskEntity)

    @Query(
        // A manual claim has no run: drop any link left from an earlier delegated claim, or that
        // run's late answer would settle a task now owned by someone else.
        "UPDATE room_tasks SET status = 'claimed', owner_member = :member, run_id = NULL, " +
            "claimed_at_ms = :now, lease_until_ms = :leaseUntil, attempts = attempts + 1, " +
            "updated_at_ms = :now " +
            "WHERE id = :id AND status IN ('open', 'blocked') " +
            "AND (lease_until_ms IS NULL OR lease_until_ms < :now)",
    )
    suspend fun claim(id: String, member: String, now: Long, leaseUntil: Long): Int

    /**
     * Claim and delegation in ONE statement.
     *
     * Two statements (claim, then attach the run) would leave a window where a task is owned but
     * has no run: a second member woken in the same round sees `claimed` and moves on, and the
     * first member's crash leaves a lease with nothing to reconcile. The run id is also what makes
     * settling idempotent - a worker that retries after a restart cannot close a task it no longer
     * owns, because the id no longer matches.
     */
    @Query(
        "UPDATE room_tasks SET status = 'claimed', owner_member = :member, run_id = :runId, " +
            "claimed_at_ms = :now, lease_until_ms = :leaseUntil, attempts = attempts + 1, " +
            "updated_at_ms = :now " +
            "WHERE id = :id AND status IN ('open', 'blocked') " +
            "AND (lease_until_ms IS NULL OR lease_until_ms < :now)",
    )
    suspend fun claimForRun(id: String, member: String, runId: String, now: Long, leaseUntil: Long): Int

    @Query(
        "UPDATE room_tasks SET status = 'done', result = :result, lease_until_ms = NULL, " +
            "updated_at_ms = :now WHERE id = :id AND status = 'claimed' AND owner_member = :member",
    )
    suspend fun complete(id: String, member: String, result: String, now: Long): Int

    @Query(
        "UPDATE room_tasks SET status = 'blocked', blocked_on = :reason, lease_until_ms = NULL, " +
            "updated_at_ms = :now WHERE id = :id AND status = 'claimed' AND owner_member = :member",
    )
    suspend fun block(id: String, member: String, reason: String, now: Long): Int

    /**
     * A team item that cannot start (its holder left, nobody can take it): blocked with why, and
     * nobody's, whoever held it. Only an open or claimed row with no delegated run: a finished one
     * stays as it is, and a run still working on it settles it (reconcile needs its run id).
     */
    @Query(
        "UPDATE room_tasks SET status = 'blocked', blocked_on = :reason, owner_member = NULL, " +
            "lease_until_ms = NULL, updated_at_ms = :now " +
            "WHERE id = :id AND status IN ('open', 'claimed') AND run_id IS NULL",
    )
    suspend fun blockUnstartable(id: String, reason: String, now: Long): Int

    @Query(
        // A released claim has no worker, so it must not keep its run id:
        // reconcile() would otherwise settle a released task against a run that never started.
        "UPDATE room_tasks SET status = 'open', owner_member = NULL, run_id = NULL, " +
            "claimed_at_ms = NULL, lease_until_ms = NULL, updated_at_ms = :now " +
            "WHERE id = :id AND status = 'claimed'",
    )
    suspend fun release(id: String, now: Long): Int

    @Query(
        // A dropped task has no worker; its run link goes so a late answer cannot revive it.
        "UPDATE room_tasks SET status = 'dropped', run_id = NULL, lease_until_ms = NULL, " +
            "updated_at_ms = :now WHERE id = :id AND status IN ('open', 'claimed', 'blocked')",
    )
    suspend fun drop(id: String, now: Long): Int

    /**
     * Leases that ran out while nobody was looking. Every caller of the board runs this first, so a
     * task abandoned by a dead member is visible as open again rather than silently stuck.
     */
    @Query(
        // The lease is the ONLY thing keeping a run link alive. Once it
        // expires the run is presumed dead, so the link goes with it; a late answer from that run
        // is refused by settleRun (the ids no longer match) rather than closing a task that may
        // already belong to somebody else.
        "UPDATE room_tasks SET status = 'open', owner_member = NULL, run_id = NULL, " +
            "claimed_at_ms = NULL, lease_until_ms = NULL, updated_at_ms = :now " +
            "WHERE status = 'claimed' AND lease_until_ms IS NOT NULL AND lease_until_ms < :now",
    )
    suspend fun expireLeases(now: Long): Int

    /** Rows whose delegated run has finished, so the store can adopt the result (room phase 5). */
    @Query("SELECT * FROM room_tasks WHERE run_id IS NOT NULL AND status = 'claimed'")
    suspend fun withRun(): List<RoomTaskEntity>

    @Query(
        // Only a task the run still has claimed: a blocked, dropped or re-claimed task is no
        // longer that run's to settle.
        "UPDATE room_tasks SET status = :status, result = :result, blocked_on = :blockedOn, " +
            "lease_until_ms = NULL, updated_at_ms = :now " +
            "WHERE id = :id AND run_id = :runId AND status = 'claimed'",
    )
    suspend fun settleRun(
        id: String,
        runId: String,
        status: String,
        result: String?,
        blockedOn: String?,
        now: Long,
    ): Int

    /** Only a claimed row: a done, blocked, dropped or re-opened task takes no run (B7). */
    @Query("UPDATE room_tasks SET run_id = :runId, updated_at_ms = :now WHERE id = :id AND status = 'claimed'")
    suspend fun attachRun(id: String, runId: String, now: Long): Int

    /**
     * B7: a run for work [member] already holds and has no run for yet, with a lease that outlasts
     * the run (the claim's own lease may run out first, and an expired lease drops the run id).
     */
    @Query(
        "UPDATE room_tasks SET run_id = :runId, lease_until_ms = :leaseUntil, updated_at_ms = :now " +
            "WHERE id = :id AND status = 'claimed' AND owner_member = :member AND run_id IS NULL",
    )
    suspend fun attachRunToOwnClaim(id: String, member: String, runId: String, now: Long, leaseUntil: Long): Int

    @Transaction
    suspend fun expireThenRead(conversationId: String, now: Long): List<RoomTaskEntity> {
        expireLeases(now)
        return boardOnce(conversationId)
    }

    /** The room's board goes with its conversation (ConversationRepository.deleteConversation). */
    @Query("DELETE FROM room_tasks WHERE conversation_id = :conversationId")
    suspend fun deleteForConversation(conversationId: String)
}

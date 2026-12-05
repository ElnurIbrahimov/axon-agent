package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.RoomClaimEntity

/**
 * C3 - the claims list. Like the task board, each change is a conditional UPDATE whose row count
 * is the verdict: a member cannot back its own claim, back one twice, or touch a withdrawn one.
 */
@Dao
interface RoomClaimDao {

    @Query("SELECT * FROM room_claims WHERE conversation_id = :conversationId ORDER BY created_at_ms ASC")
    fun claimsFlow(conversationId: String): Flow<List<RoomClaimEntity>>

    @Query("SELECT * FROM room_claims WHERE conversation_id = :conversationId ORDER BY created_at_ms ASC")
    suspend fun claimsOnce(conversationId: String): List<RoomClaimEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(row: RoomClaimEntity)

    @Query(
        "UPDATE room_claims SET status = CASE WHEN status = 'stated' THEN 'backed' ELSE status END, " +
            "backed_by = CASE WHEN backed_by IS NULL OR backed_by = '' THEN :member ELSE backed_by || ',' || :member END, " +
            "updated_at_ms = :now " +
            "WHERE id = :id AND conversation_id = :conversationId AND kind = 'claim' " +
            "AND status IN ('stated', 'backed', 'disputed') AND (author IS NULL OR author != :member) " +
            "AND (backed_by IS NULL OR (',' || backed_by || ',') NOT LIKE ('%,' || :member || ',%'))",
    )
    suspend fun back(id: String, conversationId: String, member: String, now: Long): Int

    @Query(
        "UPDATE room_claims SET status = 'disputed', disputed_by = :member, dispute = :reason, updated_at_ms = :now " +
            "WHERE id = :id AND conversation_id = :conversationId AND kind = 'claim' " +
            "AND status IN ('stated', 'backed', 'disputed') AND (author IS NULL OR author != :member)",
    )
    suspend fun dispute(id: String, conversationId: String, member: String, reason: String, now: Long): Int

    /** [member] null = the owner, who may take anything off the list. */
    @Query(
        "UPDATE room_claims SET status = 'withdrawn', updated_at_ms = :now " +
            "WHERE id = :id AND conversation_id = :conversationId AND status != 'withdrawn' " +
            "AND (:member IS NULL OR author = :member)",
    )
    suspend fun withdraw(id: String, conversationId: String, member: String?, now: Long): Int

    /** The claims go with their conversation (ConversationRepository.purgeConversationLinks). */
    @Query("DELETE FROM room_claims WHERE conversation_id = :conversationId")
    suspend fun deleteForConversation(conversationId: String)
}

package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import me.rerere.rikkahub.data.db.entity.BehaviorEventEntity

/** v63 - mined say-do events. */
@Dao
interface BehaviorDao {

    /** IGNORE on the unique dedupe key; returns -1 when the event was already there. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(row: BehaviorEventEntity): Long

    @Query("SELECT * FROM behavior_event WHERE id = :id")
    suspend fun get(id: Long): BehaviorEventEntity?

    @Query("SELECT * FROM behavior_event WHERE dedupe_key = :dedupeKey")
    suspend fun getByDedupeKey(dedupeKey: String): BehaviorEventEntity?

    @Query("SELECT * FROM behavior_event WHERE at_ms >= :fromMs ORDER BY at_ms ASC")
    suspend fun since(fromMs: Long): List<BehaviorEventEntity>

    @Query("SELECT * FROM behavior_event WHERE kind = :kind AND at_ms >= :fromMs ORDER BY at_ms ASC")
    suspend fun byKindSince(kind: String, fromMs: Long): List<BehaviorEventEntity>

    @Query("DELETE FROM behavior_event WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("UPDATE behavior_event SET source_conversation_id = NULL WHERE source_conversation_id = :conversationId")
    suspend fun clearConversation(conversationId: String): Int

    @Query("DELETE FROM behavior_event WHERE at_ms < :ms")
    suspend fun deleteBehaviorBefore(ms: Long): Int
}

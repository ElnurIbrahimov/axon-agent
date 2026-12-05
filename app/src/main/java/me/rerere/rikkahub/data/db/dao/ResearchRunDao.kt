package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.ResearchRunEntity

@Dao
interface ResearchRunDao {
    @Insert
    suspend fun insert(run: ResearchRunEntity)

    /** Merge-import: idempotent restore by primary key. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(runs: List<ResearchRunEntity>)

    /** The runs a merged conversation owns (its chat cards render these). */
    @Query("SELECT * FROM ResearchRunEntity WHERE conversationId = :conversationId ORDER BY createdAt ASC")
    suspend fun forConversation(conversationId: String): List<ResearchRunEntity>

    @Update
    suspend fun update(run: ResearchRunEntity)

    @Query("SELECT * FROM ResearchRunEntity WHERE id = :id")
    suspend fun getById(id: String): ResearchRunEntity?

    @Query("SELECT * FROM ResearchRunEntity WHERE id = :id")
    fun observe(id: String): Flow<ResearchRunEntity?>

    @Query("SELECT * FROM ResearchRunEntity ORDER BY createdAt DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<ResearchRunEntity>

    @Query("SELECT * FROM ResearchRunEntity ORDER BY createdAt DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<ResearchRunEntity>>

    /** Research round - live progress: the stage the pipeline is currently in. */
    @Query("UPDATE ResearchRunEntity SET stage = :stage, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateStage(id: String, stage: String, updatedAt: Long)

    @Query("DELETE FROM ResearchRunEntity WHERE id = :id")
    suspend fun delete(id: String)

    /** Retention sweep: finished rows older than the cutoff. */
    @Query("DELETE FROM ResearchRunEntity WHERE status != 'running' AND updatedAt < :cutoff")
    suspend fun deleteFinishedBefore(cutoff: Long)

    /**
     * Boot sweep - a process death (or a run cancelled before its terminal
     * write landed) can leave 'running' rows stuck forever. Nothing can be running before
     * the first frame, so at boot EVERY 'running' row is stale.
     */
    @Query("UPDATE ResearchRunEntity SET status = 'failed', error = 'interrupted', updatedAt = :now WHERE status = 'running' AND id NOT IN (:keep)")
    suspend fun markRunningInterrupted(now: Long, keep: List<String> = emptyList())

    /**
     * Background deep runs the system paused (stage 'paused'), touched since [since]: WorkManager
     * runs them again and they resume from their checkpoint, so they are not leftovers.
     */
    @Query("SELECT id FROM ResearchRunEntity WHERE status = 'running' AND stage = 'paused' AND updatedAt >= :since")
    suspend fun pausedRunIds(since: Long): List<String>

    /** Hard cutoff: 'running' rows older than the cutoff are aged out of the history. */
    @Query("DELETE FROM ResearchRunEntity WHERE status = 'running' AND updatedAt < :cutoff")
    suspend fun deleteStaleRunning(cutoff: Long)

    /** D-9 program Phase 9 - research runs started in [startMs, endMs) for the recap. */
    @Query("SELECT COUNT(*) FROM ResearchRunEntity WHERE createdAt >= :startMs AND createdAt < :endMs")
    suspend fun countCreatedBetween(startMs: Long, endMs: Long): Int

    /** Purge a deleted chat's derived rows. */
    @Query("DELETE FROM ResearchRunEntity WHERE conversationId = :conversationId")
    suspend fun deleteForConversation(conversationId: String)

    /**
     * Rows an incognito chat left before incognito research stopped being recorded. Only chats
     * that still exist and are incognito: a row whose chat is gone is left alone.
     */
    @Query("DELETE FROM ResearchRunEntity WHERE conversationId IN (SELECT id FROM ConversationEntity WHERE is_ephemeral = 1)")
    suspend fun deleteForIncognitoConversations(): Int
}

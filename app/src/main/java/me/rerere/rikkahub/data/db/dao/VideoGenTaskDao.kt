package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity

@Dao
interface VideoGenTaskDao {
    @Insert
    suspend fun insert(task: VideoGenTaskEntity)

    /** Merge-import: idempotent restore by primary key. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(tasks: List<VideoGenTaskEntity>)

    /** The tasks a merged conversation owns (its chat cards render these). */
    @Query("SELECT * FROM VideoGenTaskEntity WHERE conversationId = :conversationId ORDER BY createdAt ASC")
    suspend fun forConversation(conversationId: String): List<VideoGenTaskEntity>

    @Update
    suspend fun update(task: VideoGenTaskEntity)

    @Query("SELECT * FROM VideoGenTaskEntity WHERE id = :id")
    suspend fun getById(id: String): VideoGenTaskEntity?

    @Query("SELECT * FROM VideoGenTaskEntity WHERE id = :id")
    fun observe(id: String): Flow<VideoGenTaskEntity?>

    @Query("SELECT * FROM VideoGenTaskEntity ORDER BY createdAt DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<VideoGenTaskEntity>

    /** Tasks whose provider-side work is not finished yet - the boot/resume sweep. */
    @Query("SELECT * FROM VideoGenTaskEntity WHERE status IN ('pending', 'running') ORDER BY createdAt ASC")
    suspend fun unfinished(): List<VideoGenTaskEntity>

    /** Closes a job the app stops asking about; one a poll ended meanwhile is left alone (returns 0). */
    @Query("UPDATE VideoGenTaskEntity SET status = 'failed', error = :error, notified = 0, updatedAt = :now WHERE id = :id AND status IN ('pending', 'running')")
    suspend fun giveUp(id: String, error: String, now: Long): Int

    /** Opens a job again that failed with one of [errors]; any other is left alone (returns 0). */
    @Query(
        "UPDATE VideoGenTaskEntity SET status = 'running', error = NULL, notified = 0, updatedAt = :now " +
            "WHERE id = :id AND status = 'failed' AND error IN (:errors)",
    )
    suspend fun reopen(id: String, errors: List<String>, now: Long): Int

    /** A finished job's notice was shown; a job opened again meanwhile still owes its next one. */
    @Query("UPDATE VideoGenTaskEntity SET notified = 1, updatedAt = :now WHERE id = :id AND status IN ('succeeded', 'failed')")
    suspend fun markNotified(id: String, now: Long): Int

    /** He was told why an open job's finished video is not on the phone ([error]); a new reason since then is still to tell. */
    @Query("UPDATE VideoGenTaskEntity SET notified = 1 WHERE id = :id AND status IN ('pending', 'running') AND error = :error")
    suspend fun markToldNotSaved(id: String, error: String): Int

    @Query("DELETE FROM VideoGenTaskEntity WHERE id = :id")
    suspend fun delete(id: String)

    /**
     * Full-protocol round - terminal rows whose notification was never delivered (the
     * worker skipped while notifications were off, and nothing ever re-scanned: the
     * comment's "can still surface later" was fiction). The boot resume sweep delivers
     * these once notifications are enabled again.
     */
    @Query("SELECT * FROM VideoGenTaskEntity WHERE notified = 0 AND status IN ('succeeded', 'failed') ORDER BY updatedAt ASC")
    suspend fun terminalUnnotified(): List<VideoGenTaskEntity>

    /** Retention sweep: finished rows older than the cutoff. */
    @Query("DELETE FROM VideoGenTaskEntity WHERE status IN ('succeeded', 'failed') AND updatedAt < :cutoff")
    suspend fun deleteFinishedBefore(cutoff: Long)

    /** Purge a deleted chat's derived rows. */
    @Query("DELETE FROM VideoGenTaskEntity WHERE conversationId = :conversationId")
    suspend fun deleteForConversation(conversationId: String)
}

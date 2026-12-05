package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import me.rerere.rikkahub.data.db.entity.ResearchCheckpointEntity

@Dao
interface ResearchCheckpointDao {
    @Upsert
    suspend fun upsert(row: ResearchCheckpointEntity)

    @Query("SELECT * FROM research_checkpoint WHERE run_id = :runId")
    suspend fun get(runId: String): ResearchCheckpointEntity?

    @Query("DELETE FROM research_checkpoint WHERE run_id = :runId")
    suspend fun delete(runId: String)

    /** Checkpoints nobody resumed (the work was cancelled or lost): older than [cutoff]. */
    @Query("DELETE FROM research_checkpoint WHERE updated_at < :cutoff")
    suspend fun sweep(cutoff: Long): Int
}

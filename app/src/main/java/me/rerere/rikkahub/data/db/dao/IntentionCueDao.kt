package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import me.rerere.rikkahub.data.db.entity.IntentionCueEntity

/** v63 - one cue per commitment; deleted with its commitment. */
@Dao
interface IntentionCueDao {

    @Upsert
    suspend fun upsert(row: IntentionCueEntity)

    @Query("SELECT * FROM intention_cue WHERE commitment_id = :commitmentId")
    suspend fun get(commitmentId: String): IntentionCueEntity?

    @Query("SELECT * FROM intention_cue WHERE state = :state")
    suspend fun byState(state: String): List<IntentionCueEntity>

    @Query("SELECT * FROM intention_cue")
    suspend fun all(): List<IntentionCueEntity>

    @Query("DELETE FROM intention_cue WHERE commitment_id = :commitmentId")
    suspend fun delete(commitmentId: String)
}

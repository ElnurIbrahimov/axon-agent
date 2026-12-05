package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * v61 - where a background deep research run stood, so a run the system stopped (no network, the
 * phone ending the work) resumes instead of starting over. One row per run, rewritten whole at
 * each checkpoint and deleted when the run ends.
 */
@Entity(tableName = "research_checkpoint")
data class ResearchCheckpointEntity(
    @PrimaryKey
    @ColumnInfo("run_id")
    val runId: String,
    /** A serialized ResearchCheckpoint. */
    @ColumnInfo("state_json")
    val stateJson: String,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
)

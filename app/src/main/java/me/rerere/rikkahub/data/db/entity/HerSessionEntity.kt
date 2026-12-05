package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Her Own Life - The Study (v42): one bounded headless session (a working run on a project).
 * [outcome] is `advanced` (at least one real result landed), `stalled` (ran, nothing landed)
 * or `failed` (terminal error / timeout). [tokensUsed] is best-effort (0 when unknown).
 */
@Entity(tableName = "her_session", indices = [Index(value = ["project_id", "started_at"])])
data class HerSessionEntity(
    @PrimaryKey
    val id: String,
    @ColumnInfo("project_id")
    val projectId: String,
    @ColumnInfo("started_at")
    val startedAt: Long,
    @ColumnInfo("finished_at")
    val finishedAt: Long? = null,
    @ColumnInfo("outcome")
    val outcome: String? = null,
    @ColumnInfo("steps")
    val steps: Int = 0,
    @ColumnInfo("tokens_used")
    val tokensUsed: Int = 0,
    @ColumnInfo("note")
    val note: String? = null,
)


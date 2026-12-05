package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Her Own Life - The Study (v42): one entry in a project's log.
 *
 * The honesty rule is structural: real entries (`attempt`/`result`/`failure`) are derived from
 * the session transcript AFTER the session ran - every executed tool call becomes an entry whose
 * [evidenceRef] points at the exact message + tool call that produced it
 * (`conv:<conversationId>/msg:<messageId>/tool:<toolCallId>`). `decision` entries may carry the
 * owner-note ref they answer; `summary`/`showing` carry her own words and are labeled as such.
 */
@Entity(
    tableName = "her_project_log",
    // Global recency reads sort/filter on created_at alone.
    indices = [Index(value = ["project_id", "created_at"]), Index(value = ["created_at"])],
)
data class HerProjectLogEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    @ColumnInfo("project_id")
    val projectId: String,
    @ColumnInfo("entry_type")
    val entryType: String,
    @ColumnInfo("content")
    val content: String,
    @ColumnInfo("evidence_ref")
    val evidenceRef: String? = null,
    @ColumnInfo("session_run_id")
    val sessionRunId: String? = null,
    @ColumnInfo("created_at")
    val createdAt: Long,
)

/** Entry kinds; `session_start` bookends a run, `summary`/`showing` are her own voice. */
internal val HER_LOG_ENTRY_TYPES = setOf(
    "session_start", "attempt", "result", "failure", "decision", "summary", "showing",
)

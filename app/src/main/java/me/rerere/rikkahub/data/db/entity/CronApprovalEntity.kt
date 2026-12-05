package me.rerere.rikkahub.data.db.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * A parked scheduled-run approval: the run hit a headless-blocked tool,
 * the job asked (askPolicy="ask"), and the user has not yet approved or denied it.
 */
@Entity(
    tableName = "cron_approvals",
    indices = [Index("jobId"), Index("status")],
)
data class CronApprovalEntity(
    @PrimaryKey val id: String,
    val jobId: String,
    val conversationId: String,
    val toolName: String,
    val argsJson: String,        // raw tool input, ≤2000 chars
    val runId: String? = null,   // the parked run's row id
    val createdAtMs: Long,
    val status: String,          // "parked" | "approved" | "denied"
    val resolvedAtMs: Long? = null,
)

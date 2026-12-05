package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * SOTA plan 2.2 - the commitment ledger: things the user said they would do, extracted
 * post-turn (behind the same gates as memory extraction). Statuses: open | done |
 * dropped | snoozed; a snoozed row carries a future due_at and returns to open when the
 * snooze passes. The source conversation is kept for trust and tap-through.
 */
@Entity(
    tableName = "commitment",
    indices = [
        Index(value = ["status"]),
        Index(value = ["due_at"]),
    ],
)
data class CommitmentEntity(
    @PrimaryKey val id: String,
    val text: String,
    val status: String,
    @ColumnInfo(name = "due_at") val dueAt: Long? = null,
    @ColumnInfo(name = "source_conversation_id") val sourceConversationId: String? = null,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    /** v46 - last time the nudge worker surfaced this row (quiet window); NULL = never. */
    @ColumnInfo(name = "nudged_at") val nudgedAt: Long? = null,
)

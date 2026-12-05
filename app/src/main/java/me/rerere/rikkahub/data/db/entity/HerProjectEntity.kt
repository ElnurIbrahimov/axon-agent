package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Her Own Life - The Study (v42): one sustained project Marianne chose for herself and
 * advances in bounded headless sessions. `proposed` rows wait for the owner's approval,
 * `active` rows are the one being worked on, `archived` rows keep their log and transcript
 * as history (nothing is ever deleted).
 */
// Project lists sort by updated_at; the status index alone left it unindexed.
@Entity(tableName = "her_project", indices = [Index(value = ["status"]), Index(value = ["updated_at"])])
data class HerProjectEntity(
    @PrimaryKey
    val id: String,
    @ColumnInfo("title")
    val title: String,
    @ColumnInfo("kind")
    val kind: String,
    @ColumnInfo("goal")
    val goal: String,
    @ColumnInfo("status")
    val status: String,
    @ColumnInfo("created_at")
    val createdAt: Long,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
    @ColumnInfo("archived_at")
    val archivedAt: Long? = null,
    @ColumnInfo("conversation_id")
    val conversationId: String? = null,
    @ColumnInfo("workspace_id")
    val workspaceId: String? = null,
    @ColumnInfo("source_assistant_id")
    val sourceAssistantId: String? = null,
)

/** Project kinds the proposal contract may return; unknown values coerce to `other`. */
internal val HER_PROJECT_KINDS = setOf("research", "design", "simulation", "essay", "other")

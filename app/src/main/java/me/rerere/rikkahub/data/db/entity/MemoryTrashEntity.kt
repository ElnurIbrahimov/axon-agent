package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A deleted memory, kept for [me.rerere.rikkahub.data.repository.MemoryRepository.TRASH_KEEP_MS]
 * so it can be restored from "Recently deleted". Every delete path writes one (the user, the
 * memory tool, a merge, a resolved conflict, wiping a pool); before v60 a deleted memory's last
 * text survived only as a revision under a dead id that no screen listed.
 */
@Entity(tableName = "memory_trash")
data class MemoryTrashEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo("id")
    val id: Long = 0,
    /** The memory's id when it was deleted; its revision trail still sits under this id. */
    @ColumnInfo("original_id")
    val originalId: Int,
    @ColumnInfo("assistant_id")
    val assistantId: String,
    @ColumnInfo("content")
    val content: String,
    @ColumnInfo("tags")
    val tags: String?,
    @ColumnInfo("pinned")
    val pinned: Boolean,
    @ColumnInfo("created_at")
    val createdAt: Long?,
    @ColumnInfo("source_conversation_id")
    val sourceConversationId: String?,
    /** The entity ids it was linked to, comma separated, re-attached on restore. */
    @ColumnInfo("entity_ids")
    val entityIds: String,
    @ColumnInfo("deleted_at")
    val deletedAt: Long,
    /** [MemoryTrashReason] wire value. */
    @ColumnInfo("reason")
    val reason: String,
)

/** Why a memory went to the bin (shown next to it in "Recently deleted"). */
enum class MemoryTrashReason(val wire: String) {
    DELETED("deleted"),
    MERGED("merged"),
    CONFLICT("conflict"),
    WIPED("wiped"),
    ;

    companion object {
        fun of(wire: String): MemoryTrashReason = entries.firstOrNull { it.wire == wire } ?: DELETED
    }
}

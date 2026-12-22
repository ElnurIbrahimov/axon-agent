package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Memory SOTA program (v40) - one superseded version of a memory row.
 *
 * Every content-replacing operation (edit / update / merge / conflict resolution / restore)
 * appends the REPLACED text here before overwriting the head, and a delete appends the final
 * text before the row disappears - so the truth trail is append-only and the current value in
 * `memoryentity` never erases what it replaced. [validFrom]/[validTo] describe when the
 * version was (believed) current; the head row itself is implicitly "valid to now".
 */
@Entity(tableName = "memory_revision", indices = [Index(value = ["memory_id"])])
data class MemoryRevisionEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    @ColumnInfo("memory_id")
    val memoryId: Int,
    @ColumnInfo("content")
    val content: String,
    @ColumnInfo("valid_from")
    val validFrom: Long? = null,
    @ColumnInfo("valid_to")
    val validTo: Long,
    @ColumnInfo("reason")
    val reason: String,
    @ColumnInfo("source_conversation_id")
    val sourceConversationId: String? = null,
    @ColumnInfo("created_at")
    val createdAt: Long,
)

/**
 * Reasons a revision can carry for a surviving head row; `delete` is written by the DAO's
 * delete path directly (the row is gone afterwards). Unknown values coerce to `edit`.
 */
// "review" (the weekly check-up), "insight" (a nightly summary rewritten) and "synthesis" (the daily
// profile rebuilt) used to fall back to "edit", so the history could not say why a row changed.
// "forget": the profile lost what a memory he deleted had said.
internal val MEMORY_REVISION_REASONS = setOf("edit", "update", "merge", "conflict", "restore", "review", "insight", "merge+trim", "synthesis", "forget")

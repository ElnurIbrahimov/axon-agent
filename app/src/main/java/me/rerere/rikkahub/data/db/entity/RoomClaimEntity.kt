package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * C3 (v62) - the room's claims list: what members state as fact, who backs or disputes it and
 * why, and what the room decided. A debate kept only in prose is re-argued every round; a row
 * says "Ana claims X (source: the docs); Ben disputes: it changed in v2" in one line of the cue.
 *
 * Statuses are stored by wire string, like the task board's.
 */
@Entity(
    tableName = "room_claims",
    indices = [Index(name = "idx_room_claims_conversation", value = ["conversation_id"])],
)
data class RoomClaimEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,

    @ColumnInfo(name = "conversation_id")
    val conversationId: String,

    /** `claim` | `decision`. */
    @ColumnInfo(name = "kind")
    val kind: String,

    @ColumnInfo(name = "text")
    val text: String,

    /** Assistant uuid of the member who stated it. */
    @ColumnInfo(name = "author")
    val author: String?,

    /** Where it comes from: a link, a tool result, a document. */
    @ColumnInfo(name = "source")
    val source: String?,

    /** `stated` | `backed` | `disputed` | `decided` | `withdrawn` - see [Status]. */
    @ColumnInfo(name = "status")
    val status: String,

    /** Members who back it, comma separated. */
    @ColumnInfo(name = "backed_by")
    val backedBy: String? = null,

    /** The member who disputes it last, and why. */
    @ColumnInfo(name = "disputed_by")
    val disputedBy: String? = null,

    @ColumnInfo(name = "dispute")
    val dispute: String? = null,

    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,

    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
) {
    enum class Status(val wire: String) {
        STATED("stated"),
        BACKED("backed"),
        DISPUTED("disputed"),
        DECIDED("decided"),
        WITHDRAWN("withdrawn"),
    }

    companion object {
        const val KIND_CLAIM = "claim"
        const val KIND_DECISION = "decision"
    }
}

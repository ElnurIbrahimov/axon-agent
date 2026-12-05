package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * The room's work board.
 *
 * A room is a transcript; delegation needs a board. This is that board: one row per piece of work,
 * with an owner, a status and (once delegated) the sub-agent run that is executing it.
 *
 * Why a table and not prose in the transcript: a sentence like "Coder, can you check the
 * migrations?" is invisible to the scheduler, invisible to the user's sidebar, and lost the moment
 * the member that wrote it is removed. A row can be ordered, counted, woken on and reported on.
 *
 * Statuses are stored by WIRE string, never by ordinal, for the same reason `RoomMode` is: an enum
 * reorder must not silently rewrite every stored task.
 *
 * The lease columns are not speculative: [claimed_at_ms] + [lease_until_ms] are what stop a member
 * that dies mid-claim (process death, model error, a cancelled round) from owning a task forever.
 * `RoomTaskStore.expireLeases` returns those rows to the pool with their attempt recorded.
 */
@Entity(
    tableName = "room_tasks",
    indices = [
        Index(name = "idx_room_tasks_conversation", value = ["conversation_id"]),
        Index(name = "idx_room_tasks_status", value = ["status"]),
        Index(name = "idx_room_tasks_owner", value = ["owner_member"]),
    ],
)
data class RoomTaskEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,

    @ColumnInfo(name = "conversation_id")
    val conversationId: String,

    /** The round that created the row; null when the user added it outside a round. */
    @ColumnInfo(name = "round_id")
    val roundId: String? = null,

    val title: String,

    val detail: String? = null,

    /** Assistant uuid of the owner; null means nobody has claimed it. */
    @ColumnInfo(name = "owner_member")
    val ownerMember: String? = null,

    /** `open` | `claimed` | `blocked` | `done` | `dropped` - see [Status]. */
    val status: String,

    /** What the blocked owner is waiting for, so the host can decide instead of guessing. */
    @ColumnInfo(name = "blocked_on")
    val blockedOn: String? = null,

    /** The owner's short report. Written by the member or by a delegated run's result. */
    val result: String? = null,

    /** Assistant uuid that created the row, or `user`. */
    @ColumnInfo(name = "created_by")
    val createdBy: String? = null,

    /** How many times the work was claimed and abandoned. Feeds the delegation threshold. */
    val attempts: Int = 0,

    @ColumnInfo(name = "claimed_at_ms")
    val claimedAtMs: Long? = null,

    @ColumnInfo(name = "lease_until_ms")
    val leaseUntilMs: Long? = null,

    /** Sub-agent run executing this task, when it was delegated (room phase 5). */
    @ColumnInfo(name = "run_id")
    val runId: String? = null,

    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,

    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
) {
    enum class Status(val wire: String) {
        OPEN("open"),
        CLAIMED("claimed"),
        BLOCKED("blocked"),
        DONE("done"),
        DROPPED("dropped"),
        ;

        val isTerminal: Boolean get() = this == DONE || this == DROPPED
        val isLive: Boolean get() = !isTerminal

        companion object {
            fun fromWire(value: String?): Status? = entries.firstOrNull { it.wire == value }
        }
    }
}

package me.rerere.rikkahub.room

import me.rerere.rikkahub.data.db.entity.RoomTaskEntity

/**
 * The board as the prompt sees it.
 *
 * This block rides the VOLATILE tail (the same place as [RoomPreamble.cue]), never the cached system
 * prefix: a board changes between wakes, and a changing system prompt would invalidate the whole
 * conversation prefix for a caching provider.
 *
 * An empty board renders as the empty string, not as "no tasks". A room with no work pays zero
 * tokens for the board, and the model is not invited to invent work to fill a heading.
 */
object RoomTaskBoard {

    /** Hard cap: a board that grows without one becomes the most expensive part of every wake. */
    const val MAX_ROWS = 12

    /** Per-row budget for the parts that are free text (result, blocked reason). */
    private const val NOTE_MAX = 80

    fun render(
        tasks: List<RoomTaskEntity>,
        ownerNames: Map<String, String> = emptyMap(),
    ): String {
        val live = tasks.filter { it.status != RoomTaskEntity.Status.DROPPED.wire }
        if (live.isEmpty()) return ""
        val shown = live.take(MAX_ROWS)
        return buildString {
            appendLine("## Board")
            shown.forEach { task ->
                append("- [${task.status}] ${task.title}")
                val owner = task.ownerMember?.let { ownerNames[it] }
                val note = when (task.status) {
                    RoomTaskEntity.Status.BLOCKED.wire -> task.blockedOn
                    RoomTaskEntity.Status.DONE.wire -> task.result
                    else -> null
                }?.trim()?.takeIf { it.isNotEmpty() }?.let { it.take(NOTE_MAX) }
                when {
                    owner != null && note != null -> append(" ($owner: $note)")
                    owner != null -> append(" ($owner)")
                    note != null -> append(" (${note})")
                }
                appendLine()
            }
            if (live.size > shown.size) {
                appendLine("+${live.size - shown.size} more on the board")
            }
        }.trimEnd()
    }

    /** Rows the per-wake cue carries: an empty board costs nothing. */
    const val CUE_ROWS = 6

    /** Work is still open on the board (what makes a room with no stated purpose a work room). */
    fun live(tasks: List<RoomTaskEntity>): Boolean = tasks.any {
        it.status != RoomTaskEntity.Status.DROPPED.wire && it.status != RoomTaskEntity.Status.DONE.wire
    }

    /**
     * The board inside a wake's cue: open, claimed and blocked work plus the two latest results,
     * each with its id so a member can act on it without reading the board first. Blank when
     * there is nothing live.
     */
    fun renderForCue(
        tasks: List<RoomTaskEntity>,
        ownerNames: Map<String, String> = emptyMap(),
        maxRows: Int = CUE_ROWS,
    ): String {
        val open = tasks.filter {
            it.status != RoomTaskEntity.Status.DROPPED.wire && it.status != RoomTaskEntity.Status.DONE.wire
        }
        val done = tasks.filter { it.status == RoomTaskEntity.Status.DONE.wire }
            .sortedByDescending { it.updatedAtMs }
            .take(2)
        if (open.isEmpty()) return ""
        val rows = (open + done).take(maxRows)
        return buildString {
            rows.forEach { task ->
                append("- [${task.status}] ${task.title.take(NOTE_MAX * 2)}")
                val owner = task.ownerMember?.let { ownerNames[it] ?: it }
                val note = when (task.status) {
                    RoomTaskEntity.Status.BLOCKED.wire -> task.blockedOn
                    RoomTaskEntity.Status.DONE.wire -> task.result
                    else -> null
                }?.trim()?.takeIf { it.isNotEmpty() }?.take(NOTE_MAX)
                when {
                    owner != null && note != null -> append(" ($owner: $note)")
                    owner != null -> append(" ($owner)")
                    note != null -> append(" ($note)")
                }
                append(" task_id=").append(RoomTaskFlow.shortId(task.id))
                appendLine()
            }
            val hidden = open.size + done.size - rows.size
            if (hidden > 0) appendLine("+$hidden more: room_board shows all")
        }.trimEnd()
    }
}

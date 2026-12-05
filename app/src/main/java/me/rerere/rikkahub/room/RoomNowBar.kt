package me.rerere.rikkahub.room

import kotlin.uuid.Uuid

/**
 * Rooms on the Now Bar: one live update for the whole room ("Rex, Juno answering", Stop), drawn
 * from presence. Room turns used to post none, so with the app in the background nothing said
 * who was answering.
 */
object RoomNowBar {

    /** Names shown before the rest fold into "…". */
    const val MAX_NAMES = 3

    /** Same order as the 1:1 live update's stages (thinking, tool, writing). */
    enum class Stage { THINKING, TOOL, WRITING }

    /**
     * The members answering now, in roster order: everyone presence shows at work, and [current],
     * whose words just arrived (presence may not have caught up with it yet).
     */
    fun answering(presence: RoomPresence, roster: List<Uuid>, current: Uuid?): List<Uuid> =
        roster.filter { id -> id == current || presence.members[id]?.live == true }

    /** "Rex, Juno" (at most [MAX_NAMES], then "…"); blank when nobody has a name. */
    fun names(ids: List<Uuid>, names: Map<Uuid, String>): String {
        val known = ids.mapNotNull { names[it]?.trim()?.ifBlank { null } }
        val shown = known.take(MAX_NAMES).joinToString(", ")
        return if (known.size > MAX_NAMES) "$shown…" else shown
    }

    /** What [ids] are doing, the most telling first: a tool, then writing, then thinking. */
    fun stage(presence: RoomPresence, ids: List<Uuid>): Stage {
        val states = ids.mapNotNull { presence.members[it]?.state }
        return when {
            MemberState.TOOL in states -> Stage.TOOL
            MemberState.WRITING in states -> Stage.WRITING
            else -> Stage.THINKING
        }
    }

    /** The tool one of [ids] is running, when one is. */
    fun toolName(presence: RoomPresence, ids: List<Uuid>): String? =
        ids.firstNotNullOfOrNull { id ->
            presence.members[id]?.takeIf { it.state == MemberState.TOOL }?.toolName?.ifBlank { null }
        }
}

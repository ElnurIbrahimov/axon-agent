package me.rerere.rikkahub.room

import kotlin.uuid.Uuid

/**
 * The room's roster, and whether a message gets a round at all.
 *
 * Who answers, and in what order, is [RoomInTurn]'s: every member takes its own turn, one at a
 * time. This keeps the roster rules every room shares.
 */
object RoomScheduler {

    /** Roster cap (matches the picker). The sheet recommends 2-3: transcripts get unreadable. */
    const val MAX_MEMBERS = 6

    /** Below two members a room is a chat with extra prompt cost. */
    const val MIN_MEMBERS = 2

    /** The room's roster: the host first, then the participants in the user's own order. */
    fun members(host: Uuid, participants: List<Uuid>): List<Uuid> =
        (listOf(host) + participants).distinct()

    /**
     * Participants that still exist.
     *
     * A deleted assistant stays in `participants` forever: the round cannot wake it (no name, no
     * model), so it is silently skipped, while the settings sheet keeps listing it as a member.
     * The room then claims a size it does not have. Pruning happens on the next round start,
     * because that is the first moment the roster is read anyway.
     */
    fun pruneMembers(host: Uuid, participants: List<Uuid>, names: Map<Uuid, String>): List<Uuid> =
        participants.filter { id -> id != host && names.containsKey(id) }

    /**
     * Whether this conversation gets a round at all.
     *
     * Headless senders are refused here as well as in the caller: cron, Telegram, the browser's
     * mini chat, sub-agents and workflows must keep driving the host with exactly one turn. A
     * scheduled job that fans out to a whole roster spends N times the tokens for an audience of
     * nobody, and there is no UI to stop it.
     */
    fun shouldRun(mode: RoomMode, isHeadless: Boolean, memberCount: Int): Boolean =
        mode.isRoom && !isHeadless && memberCount >= MIN_MEMBERS
}

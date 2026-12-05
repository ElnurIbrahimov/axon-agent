package me.rerere.rikkahub.room

/**
 * audit/rooms (P1) - how a group conversation decides who gets a turn.
 *
 * Persisted in `ConversationEntity.room_mode` as the [wire] string (never the ordinal: an enum
 * reorder must not silently rewrite every stored room). Unknown or empty values decode to
 * [NONE], which keeps a corrupted or downgraded row a plain 1:1 conversation.
 */
enum class RoomMode(val wire: String) {
    /** Not a room. The conversation is a normal 1:1 chat. */
    NONE(""),

    /**
     * Only the members the user @-mentioned are woken, in mention order; with no mention the
     * host answers. One turn per user message in the common case - the cheap default.
     */
    MENTION("mention"),

    /** The host answers, and may pull in at most one colleague by @-mentioning it. */
    HOST_INVITES("host_invites"),

    /** Every member is woken (capped). Explicitly expensive; never the default. */
    OPEN_FLOOR("open_floor"),

    /**
     * A panel, not a conversation.
     *
     * `open_floor` is a discussion: each turn reacts to the one before it, so the last speaker
     * wins and the first speaker anchors. A panel asks the SAME question of everybody and lets the
     * host reconcile afterwards, which is the shape you want when the answers should be
     * independent - a second opinion, a sanity check, or two models with different strengths.
     *
     * The difference is in the cue, not the runner: a stance turn is told not to build on a
     * colleague's answer, and the final turn is the host synthesising. Wakes stay capped at
     * [RoomScheduler.MAX_WAKES_PER_ROUND], so a panel of N members spends one wake per stance plus
     * the host's summary.
     */
    PANEL("panel");

    val isRoom: Boolean get() = this != NONE

    companion object {
        fun fromWire(value: String?): RoomMode =
            entries.firstOrNull { it.wire == value } ?: NONE
    }
}

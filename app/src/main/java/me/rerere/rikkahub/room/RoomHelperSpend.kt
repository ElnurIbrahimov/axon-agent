package me.rerere.rikkahub.room

import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.usage.HelperCost

/**
 * A room's helper calls in its daily spend (the pick, the relevance checks, the standing, the split
 * check, the minutes, the title, extraction, compaction): they used to go only to the background
 * ledger, so "$0.31 of $0.50 today" under-counted and the cap let the room keep spending.
 *
 * A helper call adds its price and its uncached tokens. It never counts as an unpriced turn: a free
 * fast model (on the phone, say) must not switch on the token cap for a room whose members are
 * priced; when members are unpriced, its tokens count toward that cap like theirs.
 */
object RoomHelperSpend {

    /** [config] with [cost] added to [day]'s spend (a stored spend from another day starts over). */
    internal fun add(config: RoomConfig, day: String, cost: HelperCost): RoomConfig {
        val today = config.spentToday(day)
        return config.copy(
            spend = today.copy(
                day = day,
                usd = today.usd + (cost.usd ?: 0.0),
                tokens = today.tokens + cost.tokens.coerceAtLeast(0),
            ),
        )
    }

    /** [conversation] with the call counted, or unchanged when it is not a room. */
    internal fun apply(conversation: Conversation, day: String, cost: HelperCost): Conversation =
        if (!conversation.roomMode.isRoom) conversation else conversation.copy(roomConfig = add(conversation.roomConfig, day, cost))
}

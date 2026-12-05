package me.rerere.rikkahub.data.telegram

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** The getUpdates offset after a batch: one past its highest update id, never backwards. */
internal fun nextOffset(current: Long, ids: List<Long>): Long =
    maxOf(current, (ids.maxOrNull() ?: -1L) + 1L)

internal fun JsonObject.updateId(): Long? = this["update_id"]?.jsonPrimitive?.longOrNull

/**
 * The newest [capacity] update ids the bot has handed out. A stall recycle can re-read an
 * offset saved a moment before its loop was cancelled, and Telegram then sends the same
 * updates again: a repeat is skipped instead of being answered twice.
 */
internal class RecentUpdateIds(private val capacity: Int) {
    private val ids = LinkedHashSet<Long>()

    /** True the first time [id] is seen; false for a repeat. */
    @Synchronized
    fun add(id: Long): Boolean {
        if (!ids.add(id)) return false
        if (ids.size > capacity) ids.remove(ids.first())
        return true
    }

    /** Forget every id: a new bot token starts a different id space. */
    @Synchronized
    fun clear() = ids.clear()
}

/**
 * One getUpdates batch: the offset to poll from next and the updates not handed out before.
 * The offset is [persist]ed before this returns, so before any of them is dispatched: a kill
 * mid-dispatch loses at most this batch's unfinished replies instead of answering it twice,
 * the safer side for an agent that acts on messages.
 */
internal suspend fun takeNewUpdates(
    offset: Long,
    updates: List<JsonObject>,
    seen: RecentUpdateIds,
    persist: suspend (Long) -> Unit,
): Pair<Long, List<JsonObject>> {
    val next = nextOffset(offset, updates.mapNotNull { it.updateId() })
    if (next != offset) persist(next)
    val fresh = updates.filter { u -> u.updateId()?.let { seen.add(it) } ?: true }
    return next to fresh
}

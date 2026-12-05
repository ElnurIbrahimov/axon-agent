package me.rerere.rikkahub.data.chat

import android.content.Context
import androidx.core.content.edit
import me.rerere.rikkahub.room.RoomSeen
import me.rerere.rikkahub.room.RoomSeenMarks
import kotlin.uuid.Uuid

/**
 * C4 - where he left each room, for its "Since you left" card: the seen mark ([RoomSeen]) and his
 * last few messages typed in the app. Its own small file, keyed by room: not the settings, and not
 * the conversation (writing it would bump its updateAt and reorder the drawer).
 */
class RoomSeenStore(context: Context) : RoomSeenMarks {
    private val prefs = context.getSharedPreferences("room_seen", Context.MODE_PRIVATE)

    override fun mark(room: Uuid): Long? {
        val key = room.toString()
        return if (prefs.contains(key)) prefs.getLong(key, 0L) else null
    }

    /** [newestMs] null: the room shows nothing yet. */
    @Synchronized
    override fun advance(room: Uuid, newestMs: Long?) {
        val current = mark(room)
        val next = RoomSeen.next(current, newestMs)
        if (next != current) prefs.edit { putLong(room.toString(), next) }
    }

    /** Newest last. */
    override fun typedHere(room: Uuid): Set<Uuid> =
        prefs.getString(typedKey(room), null)
            ?.split(',')
            ?.mapNotNullTo(LinkedHashSet()) { raw -> runCatching { Uuid.parse(raw) }.getOrNull() }
            .orEmpty()

    /** [message] is his, typed here: never news on this room's card. Only the last few are kept. */
    @Synchronized
    fun typed(room: Uuid, message: Uuid) {
        val kept = (typedHere(room) - message + message).toList().takeLast(TYPED_KEPT)
        prefs.edit { putString(typedKey(room), kept.joinToString(",")) }
    }

    private fun typedKey(room: Uuid) = "$room.typed"

    private companion object {
        /** A room's typed-here list only has to cover messages that land after he left: a few. */
        const val TYPED_KEPT = 8
    }
}

package me.rerere.rikkahub.data.chat

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

private val Context.readingSpotsDataStore by preferencesDataStore(name = "chat_reading_spots")
private val READING_SPOTS_KEY = stringPreferencesKey("reading_spots_json")

/** Chats whose reading spot is kept; the least recently read are forgotten first. */
internal const val MAX_READING_SPOTS = 200

/**
 * Where a chat was left: the message at the top of the screen and how far it was scrolled into,
 * or [atBottom] when it was read to the end (it then reopens at the newest message).
 */
@Serializable
data class ReadingSpot(
    val nodeId: String = "",
    val offset: Int = 0,
    val atBottom: Boolean = true,
    val updatedAtMs: Long = 0,
)

@Serializable
data class ReadingSpots(val spots: Map<String, ReadingSpot> = emptyMap())

/** Pure: store one chat's spot, keeping the [max] most recently read chats. */
internal fun upsertReadingSpot(
    state: ReadingSpots,
    conversationId: String,
    spot: ReadingSpot,
    max: Int = MAX_READING_SPOTS,
): ReadingSpots {
    val next = state.spots + (conversationId to spot)
    if (next.size <= max) return ReadingSpots(next)
    return ReadingSpots(
        next.entries.sortedByDescending { it.value.updatedAtMs }.take(max).associate { it.key to it.value },
    )
}

/**
 * The list position a chat reopens at: the saved message's row and offset. Null means the
 * bottom: nothing saved, read to the end, or the saved message was deleted since.
 */
internal fun readingSpotTarget(spot: ReadingSpot?, rowOf: (Uuid) -> Int): Pair<Int, Int>? {
    if (spot == null || spot.atBottom) return null
    val id = runCatching { Uuid.parse(spot.nodeId) }.getOrNull() ?: return null
    val row = rowOf(id)
    return if (row >= 0) row to spot.offset.coerceAtLeast(0) else null
}

/** Per-chat reading spots, in their own small store (the settings store stays untouched). */
class ReadingSpotStore(context: Context) {
    private val store = context.readingSpotsDataStore

    suspend fun get(conversationId: String): ReadingSpot? = decode(store.data.first()[READING_SPOTS_KEY]).spots[conversationId]

    suspend fun save(conversationId: String, spot: ReadingSpot) {
        store.edit { prefs ->
            val next = upsertReadingSpot(decode(prefs[READING_SPOTS_KEY]), conversationId, spot)
            prefs[READING_SPOTS_KEY] = JsonInstant.encodeToString(ReadingSpots.serializer(), next)
        }
    }

    private fun decode(raw: String?): ReadingSpots =
        raw?.let { runCatching { JsonInstant.decodeFromString(ReadingSpots.serializer(), it) }.getOrNull() }
            ?: ReadingSpots()
}

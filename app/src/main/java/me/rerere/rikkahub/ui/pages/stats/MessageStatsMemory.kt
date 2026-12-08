package me.rerere.rikkahub.ui.pages.stats

import android.util.Log
import androidx.room.InvalidationTracker
import androidx.room.RoomDatabase
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.data.db.dao.MessageStatsRow

private const val TAG = "StatsMemory"
private const val MESSAGE_TABLE = "message_node"
private const val CONVERSATION_TABLE = "ConversationEntity"

/**
 * The last read of every stored message for the Stats page, kept while the app runs.
 *
 * That read is the slow part of the page, so it is repeated only after a chat changed. Room reports
 * each write to the chat tables; a read that began before a write no longer counts as current. A
 * chat's update time cannot tell: a room turn saves its reply without touching it, and a regenerate
 * or a reply's token count rewrites a row in place, so the row count stays the same too.
 */
internal class MessageStatsMemory {
    private class Kept(val windowStart: String, val atWrite: Long, val rows: List<MessageStatsRow>)

    private val writes = AtomicLong()
    private val lock = Mutex()

    @Volatile
    private var watched: RoomDatabase? = null

    @Volatile
    private var kept: Kept? = null

    private val observer = object : InvalidationTracker.Observer(arrayOf(MESSAGE_TABLE, CONVERSATION_TABLE)) {
        override fun onInvalidated(tables: Set<String>) {
            messagesChanged()
        }
    }

    /** A chat was written: what is kept no longer counts as current. */
    fun messagesChanged() {
        writes.incrementAndGet()
    }

    /**
     * Starts taking [database]'s write notices. Room blocks while it sets them up, so call this off
     * the main thread. Until it succeeds nothing kept counts as current: every visit reads again.
     */
    fun watch(database: RoomDatabase) {
        synchronized(this) {
            if (watched === database) return
            try {
                database.invalidationTracker.addObserver(observer)
            } catch (e: Exception) {
                Log.w(TAG, "chat writes cannot be watched; the stats page reads every message on each visit", e)
                return
            }
            // What was kept came from another database.
            kept = null
            watched = database
        }
    }

    /** True when the kept read is for [windowStart] and no chat was written since it began. */
    fun isCurrent(windowStart: String): Boolean {
        val last = kept ?: return false
        return isCurrent(last, windowStart)
    }

    /** The kept rows while they are current; otherwise a fresh [read], kept in their place. */
    suspend fun rows(windowStart: String, read: suspend () -> List<MessageStatsRow>): List<MessageStatsRow> =
        lock.withLock {
            // Room sends its change notice a moment after a write commits: catch up first, so a
            // reply saved just before this visit is never missed.
            watched?.let { database ->
                try {
                    database.invalidationTracker.refreshVersionsSync()
                } catch (e: Exception) {
                    Log.w(TAG, "chat write notices could not be refreshed; reading every message again", e)
                    messagesChanged()
                }
            }
            val last = kept
            if (last != null && isCurrent(last, windowStart)) return@withLock last.rows
            val before = writes.get()
            val fresh = read()
            kept = Kept(windowStart, before, fresh)
            fresh
        }

    private fun isCurrent(last: Kept, windowStart: String): Boolean =
        watched != null && last.windowStart == windowStart && last.atWrite == writes.get()
}

/** What the Stats page keeps between visits while the app runs. */
internal object StatsMemory {
    val messages = MessageStatsMemory()

    /** The numbers shown last; the next visit shows them at once while it refreshes them. */
    @Volatile
    var lastShown: AppStats? = null
}

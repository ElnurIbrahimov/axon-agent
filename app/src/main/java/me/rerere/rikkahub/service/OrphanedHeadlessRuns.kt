package me.rerere.rikkahub.service

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private const val TAG = "OrphanedHeadlessRuns"
private const val PREFS_NAME = "orphaned_headless_runs"
private const val PREFS_KEY = "orphaned"

/**
 * Interrupted background runs are KEPT, not deleted.
 *
 * The old startup sweep deleted every headless conversation whose worker died mid-run. That
 * silently destroyed the record of the work AND broke the completion notification's deep
 * link (tapping it opened a conversation that no longer existed). Now the sweep:
 *  1. renames the conversation to an "[Interrupted] …" title so it is self-explanatory,
 *  2. records its id here (persisted across processes),
 *  3. leaves it in place so the deep link stays valid,
 *  4. deletes it only after [DEFAULT_TTL_MS] (7 days) on a later boot.
 *
 * Pure encode/decode helpers are top-level so the TTL/format rules are unit-testable
 * without Android.
 */
object OrphanedHeadlessRuns {

    /** Keep interrupted runs for a week: long enough to read the result, short enough to bound growth. */
    const val DEFAULT_TTL_MS = 7L * 24 * 60 * 60 * 1000

    private val entries = ConcurrentHashMap<String, Long>()
    @Volatile private var prefs: SharedPreferences? = null

    /** Idempotent; call during app startup before the sweep. */
    fun init(context: Context) {
        if (prefs != null) return
        val store = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = store
        decodeOrphanedRuns(store.getString(PREFS_KEY, null)).forEach { (id, ts) ->
            entries[id] = ts
        }
        Log.d(TAG, "init: restored ${entries.size} interrupted run(s)")
    }

    fun mark(conversationId: Uuid, nowMs: Long = System.currentTimeMillis()) {
        entries[conversationId.toString()] = nowMs
        persist()
    }

    fun all(): Map<String, Long> = entries.toMap()

    /**
     * Forgets the mark on [conversationId] (the chat is in use again, or it never was a throwaway
     * run). Returns true when there was a mark to forget.
     */
    fun clear(conversationId: Uuid): Boolean {
        val removed = entries.remove(conversationId.toString()) != null
        if (removed) persist()
        return removed
    }

    /**
     * Removes and returns every entry older than [ttlMs] (default 7 days). The caller deletes
     * the corresponding conversations.
     */
    fun pruneExpired(
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = DEFAULT_TTL_MS,
    ): List<Uuid> {
        val expired = entries.filterValues { nowMs - it >= ttlMs }.keys.toList()
        if (expired.isNotEmpty()) {
            expired.forEach(entries::remove)
            persist()
        }
        return expired.mapNotNull { raw -> runCatching { Uuid.parse(raw) }.getOrNull() }
    }

    internal fun clearForTest() {
        entries.clear()
        persist()
    }

    private fun persist() {
        val p = prefs ?: return
        p.edit { putString(PREFS_KEY, encodeOrphanedRuns(entries.toMap())) }
    }
}

/** What the start-up sweep knows about one marked conversation. */
internal data class OrphanMarkView(
    val exists: Boolean,
    val isRoom: Boolean,
    /** Bound to a Telegram chat: the owner's own channel, never a throwaway background run. */
    val isOwnerChannel: Boolean,
    val updatedAtMs: Long,
    val title: String,
)

/**
 * Marks that must never count down to the 7-day delete: the conversation is gone already, is a
 * room or the owner's Telegram chat, or has been used since it was marked. A Telegram turn cut by
 * a crash used to get its whole chat deleted a week later even while the owner kept chatting in
 * it, because nothing ever removed the mark.
 */
internal fun isStaleOrphanMark(view: OrphanMarkView, markedAtMs: Long): Boolean =
    !view.exists || view.isRoom || view.isOwnerChannel || view.updatedAtMs > markedAtMs + ORPHAN_REUSE_SLACK_MS

/**
 * A chat that held more than the interrupted run - an earlier delivery at the top, or more than
 * one user turn (the Daily brief writes every morning into the same chat) - is the owner's
 * record, not a throwaway run: the sweep must never queue it for the 7-day delete.
 */
internal fun holdsMoreThanOneRun(messages: List<me.rerere.ai.ui.UIMessage>): Boolean {
    val turns = messages.filter { it.role != me.rerere.ai.core.MessageRole.SYSTEM }
    return turns.firstOrNull()?.role == me.rerere.ai.core.MessageRole.ASSISTANT ||
        turns.count { it.role == me.rerere.ai.core.MessageRole.USER } >= 2
}

/** The sweep's own rename lands just before the mark; anything later than this is real use. */
internal const val ORPHAN_REUSE_SLACK_MS = 5_000L

/**
 * Clears every stale mark in [marks] (id → marked-at) and takes the "[Interrupted]" prefix off a
 * kept conversation's title. Runs before the expired marks are deleted. Returns the cleared ids.
 */
internal suspend fun releaseStaleOrphanMarks(
    marks: Map<String, Long>,
    titlePrefix: String,
    view: suspend (Uuid) -> OrphanMarkView,
    clear: (Uuid) -> Unit,
    rename: suspend (Uuid, String) -> Unit,
): List<Uuid> {
    val released = mutableListOf<Uuid>()
    for ((raw, markedAt) in marks) {
        val id = runCatching { Uuid.parse(raw) }
            .onFailure { Log.w(TAG, "dropping an unparseable mark: $raw") }
            .getOrNull() ?: continue
        val current = view(id)
        if (!isStaleOrphanMark(current, markedAt)) continue
        clear(id)
        released += id
        if (current.exists && current.title.startsWith(titlePrefix)) {
            rename(id, current.title.removePrefix(titlePrefix).trimStart())
        }
    }
    return released
}

/** Serializes `uuid|epochMs` entries, comma separated. */
internal fun encodeOrphanedRuns(entries: Map<String, Long>): String =
    entries.entries.joinToString(",") { (id, ts) -> "$id|$ts" }

/**
 * Parses [raw] leniently: malformed pairs are dropped, duplicate ids keep the newest
 * timestamp (a re-marked run must not expire early). Pure for unit testing.
 */
internal fun decodeOrphanedRuns(raw: String?): Map<String, Long> {
    if (raw.isNullOrBlank()) return emptyMap()
    val out = LinkedHashMap<String, Long>()
    raw.split(',').forEach { pair ->
        val separator = pair.lastIndexOf('|')
        if (separator <= 0) return@forEach
        val id = pair.substring(0, separator).trim()
        val timestamp = pair.substring(separator + 1).trim().toLongOrNull() ?: return@forEach
        val existing = out[id]
        if (existing == null || timestamp > existing) out[id] = timestamp
    }
    return out
}

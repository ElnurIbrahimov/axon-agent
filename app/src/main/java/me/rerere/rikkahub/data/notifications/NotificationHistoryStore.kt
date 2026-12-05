package me.rerere.rikkahub.data.notifications

import android.util.Log
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.db.dao.NotificationHistoryDao
import me.rerere.rikkahub.data.db.entity.NotificationHistoryEntity
import me.rerere.rikkahub.workflow.record.ScreenRecorder

/**
 * The notification history in the database, kept [RETENTION_MS] so "what did I miss" still
 * works after the app is killed or updated (the listener's in-memory ring is lost then).
 * Password and authenticator apps ([ScreenRecorder.SENSITIVE_PACKAGES]) and the apps he left
 * out ([leftOut]) are never written. Never in a backup archive (DatabaseBackup.PRIVATE_LOG_TABLES).
 */
class NotificationHistoryStore(
    private val dao: NotificationHistoryDao,
    private val leftOut: suspend () -> Set<String> = { emptySet() },
) {
    /** Writes [entry]; false when it was skipped. */
    suspend fun record(entry: NotificationEntry): Boolean {
        if (isSensitive(entry.packageName) || entry.packageName in leftOut()) return false
        return dao.record(entry.toRow(), replaceSameKey = entry.ongoing, keepPerKey = MAX_ROWS_PER_NOTIFICATION)
    }

    /**
     * Deletes what is older than [RETENTION_MS], and anything kept from an app he has left out
     * since (the page's immediate delete can miss a write in flight, or be cancelled with the
     * page). The number of rows removed.
     */
    suspend fun prune(nowMs: Long = System.currentTimeMillis()): Int {
        val old = dao.deleteBefore(nowMs - RETENTION_MS)
        val hidden = leftOut()
        return old + if (hidden.isEmpty()) 0 else dao.deletePackages(hidden.toList())
    }

    /** Forgets what was kept from [packageName] (he just left it out). */
    suspend fun forgetPackage(packageName: String): Int = dao.deletePackage(packageName)

    /** The apps with a kept notification, package to app name, for the "Apps left out" picker. */
    suspend fun seenApps(): Map<String, String> = dao.seenApps().associate { it.packageName to it.label }

    /**
     * [entries] without the apps the history never keeps, for the in-memory ring's answer: what
     * the assistant sees must not depend on whether anything was stored yet.
     */
    suspend fun visible(entries: List<NotificationEntry>): List<NotificationEntry> {
        val hidden = leftOut()
        return entries.filterNot { isSensitive(it.packageName) || it.packageName in hidden }
    }

    /**
     * Rows inside the 3-day window (0 right after install or a restore, or with notification
     * access never granted); stale rows waiting for the prune don't count.
     */
    suspend fun count(nowMs: Long = System.currentTimeMillis()): Int = dao.countSince(nowMs - RETENTION_MS)

    /**
     * The newest [limit] entries posted at or after [sinceMs], oldest first (the ring's order).
     * [needle] (as he or the model typed it) is a case-insensitive substring of the package or
     * the app label. The app names are matched here, every letter folded (the phone's SQLite
     * folds ASCII only, and "вконтакте" must find "ВКонтакте"); the package match, the filter
     * and the limit run in SQL. Rows older than [RETENTION_MS] are left out even before the
     * prune has run.
     */
    suspend fun recent(
        sinceMs: Long,
        needle: String?,
        limit: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): List<NotificationEntry> {
        val fromMs = maxOf(sinceMs, nowMs - RETENTION_MS)
        val lower = needle?.lowercase()
        val labelMatches = if (lower == null) {
            emptyList()
        } else {
            dao.appsSince(fromMs, MAX_APPS_MATCHED)
                .filter { it.label.lowercase().contains(lower) }
                .map { it.packageName }
                .distinct()
        }
        return dao.search(fromMs = fromMs, lower = lower, labelMatches = labelMatches, limit = limit)
            .map { it.toEntry() }.asReversed()
    }

    companion object {
        const val RETENTION_MS = 3L * 24 * 60 * 60 * 1000

        /** App names read for one filter at most (a phone posts from a few dozen apps in 3 days). */
        private const val MAX_APPS_MATCHED = 2_000

        /** Rows one notification (one key) keeps at most, newest first. */
        const val MAX_ROWS_PER_NOTIFICATION = 20

        fun isSensitive(packageName: String): Boolean =
            ScreenRecorder.SENSITIVE_PACKAGES.any { packageName.startsWith(it) }

        private val titles = ListSerializer(String.serializer())

        private fun NotificationEntry.toRow() = NotificationHistoryEntity(
            key = key,
            packageName = packageName,
            label = label,
            title = title,
            text = text,
            subText = subText,
            postTimeMs = postTimeMs,
            actionTitles = Json.encodeToString(titles, actionTitles),
        )

        private fun NotificationHistoryEntity.toEntry() = NotificationEntry(
            key = key,
            packageName = packageName,
            label = label,
            title = title,
            text = text,
            subText = subText,
            postTimeMs = postTimeMs,
            actionTitles = runCatching { Json.decodeFromString(titles, actionTitles) }
                .onFailure { Log.w(TAG, "unreadable action titles on history row $id", it) }
                .getOrDefault(emptyList()),
        )

        private const val TAG = "NotificationHistory"
    }
}

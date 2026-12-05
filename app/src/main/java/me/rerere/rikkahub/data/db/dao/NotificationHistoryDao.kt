package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import me.rerere.rikkahub.data.db.entity.NotificationHistoryEntity

/** The 3-day notification history (v65). */
@Dao
interface NotificationHistoryDao {
    @Insert
    suspend fun insert(row: NotificationHistoryEntity): Long

    @Query("SELECT count(*) FROM notification_history WHERE post_time_ms >= :fromMs")
    suspend fun countSince(fromMs: Long): Int

    /**
     * The newest [limit] rows posted at or after [fromMs], newest first. With a needle, a row
     * matches when its package contains [lower] (package names are ASCII, which SQLite's lower()
     * folds) or its package is one of [labelMatches], the apps whose name matched in Kotlin:
     * the phone's SQLite folds no other letters.
     */
    @Query(
        "SELECT * FROM notification_history WHERE post_time_ms >= :fromMs AND (:lower IS NULL " +
            "OR instr(lower(package_name), :lower) > 0 OR package_name IN (:labelMatches)) " +
            "ORDER BY post_time_ms DESC, id DESC LIMIT :limit",
    )
    suspend fun search(fromMs: Long, lower: String?, labelMatches: List<String>, limit: Int): List<NotificationHistoryEntity>

    /** The apps (package and app name) posted at or after [fromMs], at most [cap]. */
    @Query("SELECT DISTINCT package_name AS packageName, label FROM notification_history WHERE post_time_ms >= :fromMs LIMIT :cap")
    suspend fun appsSince(fromMs: Long, cap: Int): List<NotificationHistoryApp>

    @Query("SELECT * FROM notification_history WHERE `key` = :key ORDER BY post_time_ms DESC, id DESC LIMIT 1")
    suspend fun latestForKey(key: String): NotificationHistoryEntity?

    @Query("DELETE FROM notification_history WHERE `key` = :key")
    suspend fun deleteKey(key: String): Int

    /**
     * Writes [row]. A persistent notification ([replaceSameKey]: music, downloads) keeps only its
     * newest state; any other one gets a row per new content, and an identical re-post is
     * skipped. A post older than the newest one kept for its key (an update that arrived late)
     * never replaces it, and one notification keeps at most its newest [keepPerKey] rows (a
     * busy group chat or a ticking score must not crowd out everything else). False when
     * nothing was written.
     */
    @Transaction
    suspend fun record(row: NotificationHistoryEntity, replaceSameKey: Boolean, keepPerKey: Int): Boolean {
        val last = latestForKey(row.key)
        if (last != null && row.postTimeMs < last.postTimeMs) return false
        if (replaceSameKey) {
            deleteKey(row.key)
        } else if (last != null && last.title == row.title && last.text == row.text && last.subText == row.subText) {
            return false
        }
        insert(row)
        trimKey(row.key, keepPerKey)
        return true
    }

    @Query(
        "DELETE FROM notification_history WHERE `key` = :key AND id NOT IN " +
            "(SELECT id FROM notification_history WHERE `key` = :key ORDER BY post_time_ms DESC, id DESC LIMIT :keep)",
    )
    suspend fun trimKey(key: String, keep: Int): Int

    /** Newest first. */
    @Query("SELECT * FROM notification_history WHERE post_time_ms >= :sinceMs ORDER BY post_time_ms DESC, id DESC LIMIT :limit")
    suspend fun since(sinceMs: Long, limit: Int): List<NotificationHistoryEntity>

    @Query("DELETE FROM notification_history WHERE post_time_ms < :cutoffMs")
    suspend fun deleteBefore(cutoffMs: Long): Int

    @Query("DELETE FROM notification_history WHERE package_name = :packageName")
    suspend fun deletePackage(packageName: String): Int

    @Query("DELETE FROM notification_history WHERE package_name IN (:packageNames)")
    suspend fun deletePackages(packageNames: List<String>): Int

    /** Every app with a kept notification, with its app name. */
    @Query("SELECT package_name AS packageName, MAX(label) AS label FROM notification_history GROUP BY package_name")
    suspend fun seenApps(): List<NotificationHistoryApp>
}

/** An app seen in the notification history: its package and its app name. */
data class NotificationHistoryApp(val packageName: String, val label: String)

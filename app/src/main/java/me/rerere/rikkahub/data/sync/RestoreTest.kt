package me.rerere.rikkahub.data.sync

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipFile

/**
 * The weekly restore test: the newest local snapshot is unpacked into a scratch copy, the
 * database must pass SQLite's integrity check and hold the chats. A backup nobody ever tried
 * to restore is a hope, not a backup; this finds a broken one while the good copies still exist.
 * Nothing is restored: the scratch copy is deleted afterwards.
 */
internal object RestoreTest {
    private const val TAG = "RestoreTest"
    private const val PREFS = "restore_test"
    const val INTERVAL_MS = 7L * 24 * 60 * 60 * 1000

    /** The detail of a test skipped for lack of free space (chats = -1). */
    const val SKIPPED_NO_ROOM = "skipped: not enough free space to unpack the copy"

    data class Outcome(
        val atMs: Long,
        val ok: Boolean,
        val chats: Int,
        val snapshot: String,
        val detail: String? = null,
    )

    /** Unpacks [archive]'s database to the cache and checks it; never touches the live database. */
    // Free space without clearable cache is the cautious figure: a tight phone skips the test.
    @android.annotation.SuppressLint("UsableSpace")
    suspend fun run(context: Context, archive: File, nowMs: Long = System.currentTimeMillis()): Outcome =
        withContext(Dispatchers.IO) {
            val scratch = File(context.cacheDir, "restore-test").apply {
                deleteRecursively()
                mkdirs()
            }
            try {
                val db = File(scratch, "check.db")
                var noRoom = false
                val found = ZipFile(archive).use { zip ->
                    val entry = zip.getEntry(DatabaseBackup.ARCHIVE_DATABASE) ?: return@use false
                    if (entry.size > 0 && context.cacheDir.usableSpace < entry.size * 2) {
                        noRoom = true
                        return@use true
                    }
                    zip.getInputStream(entry).use { input -> db.outputStream().use { input.copyTo(it) } }
                    true
                }
                when {
                    // Not enough free space is not a broken backup: no verdict this week.
                    noRoom -> Outcome(nowMs, true, -1, archive.name, SKIPPED_NO_ROOM)
                    !found -> Outcome(nowMs, false, 0, archive.name, "the snapshot holds no database")
                    !backupDatabaseIntegrityOk(db) -> Outcome(nowMs, false, 0, archive.name, "the database failed its integrity check")
                    else -> Outcome(nowMs, true, chatCount(db), archive.name)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "restore test of ${archive.name} failed", e)
                Outcome(nowMs, false, 0, archive.name, e.message ?: e.javaClass.simpleName)
            } finally {
                scratch.deleteRecursively()
            }
        }

    private fun chatCount(db: File): Int =
        android.database.sqlite.SQLiteDatabase.openDatabase(
            db.absolutePath,
            null,
            android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
        ).use { database ->
            database.rawQuery("SELECT COUNT(*) FROM conversationentity", null).use { cursor ->
                if (cursor.moveToFirst()) cursor.getInt(0) else 0
            }
        }

    /** True when the last test is older than a week (or there was none). */
    fun isDue(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean =
        last(context)?.let { nowMs - it.atMs >= INTERVAL_MS } ?: true

    fun save(context: Context, outcome: Outcome) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putLong("at", outcome.atMs)
            putBoolean("ok", outcome.ok)
            putInt("chats", outcome.chats)
            putString("snapshot", outcome.snapshot)
            putString("detail", outcome.detail)
        }
    }

    fun last(context: Context): Outcome? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val at = prefs.getLong("at", 0L).takeIf { it > 0L } ?: return null
        return Outcome(
            atMs = at,
            ok = prefs.getBoolean("ok", false),
            chats = prefs.getInt("chats", 0),
            snapshot = prefs.getString("snapshot", null).orEmpty(),
            detail = prefs.getString("detail", null),
        )
    }
}

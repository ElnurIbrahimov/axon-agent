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
 * The nightly safe backup, the copy he relies on, is also opened at the current schema
 * ([runSafeBackup]). Nothing is restored: the scratch copy is deleted afterwards.
 */
internal object RestoreTest {
    private const val TAG = "RestoreTest"
    private const val PREFS = "restore_test"
    const val INTERVAL_MS = 7L * 24 * 60 * 60 * 1000

    /** The detail of a test skipped for lack of free space (chats = -1). */
    const val SKIPPED_NO_ROOM = "skipped: not enough free space to unpack the copy"

    /** One test at a time: two workers may both find it due, and they share the scratch folder. */
    val running = kotlinx.coroutines.sync.Mutex()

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

    /**
     * The nightly safe backup, opened the way a restore opens it: decrypted with [passphrase]
     * into a scratch copy, its database integrity-checked, brought to the current schema and
     * opened by Room ([openAtCurrentSchema]), then its chats counted. Never the live database;
     * the scratch copy is deleted afterwards. [name] is the backup's name in his folder.
     */
    @android.annotation.SuppressLint("UsableSpace")
    suspend fun runSafeBackup(
        context: Context,
        encrypted: File,
        name: String,
        passphrase: CharArray,
        nowMs: Long = System.currentTimeMillis(),
        openAtCurrentSchema: (File) -> Unit = { openLikeARestore(context, it) },
    ): Outcome = withContext(Dispatchers.IO) {
        val scratch = File(context.cacheDir, "restore-test").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            if (context.cacheDir.usableSpace < encrypted.length() * 2) {
                return@withContext Outcome(nowMs, true, -1, name, SKIPPED_NO_ROOM)
            }
            val opened = File(scratch, "backup.zip")
            try {
                BackupCipher.decrypt(encrypted, opened, passphrase)
            } catch (e: java.security.GeneralSecurityException) {
                Log.w(TAG, "restore test of $name: it does not decrypt", e)
                return@withContext Outcome(nowMs, false, 0, name, "it does not open with the safe-backup passphrase")
            }
            val db = File(scratch, "check.db")
            var noRoom = false
            val found = ZipFile(opened).use { zip ->
                val entry = zip.getEntry(DatabaseBackup.ARCHIVE_DATABASE) ?: return@use false
                if (entry.size > 0 && context.cacheDir.usableSpace < entry.size * 2) {
                    noRoom = true
                    return@use true
                }
                zip.getInputStream(entry).use { input -> db.outputStream().use { input.copyTo(it) } }
                // A restore merges the WAL a backup carries before it judges the database.
                zip.getEntry(DatabaseBackup.WAL)?.let { wal ->
                    zip.getInputStream(wal).use { input -> File(db.path + "-wal").outputStream().use { input.copyTo(it) } }
                }
                true
            }
            opened.delete()
            when {
                noRoom -> Outcome(nowMs, true, -1, name, SKIPPED_NO_ROOM)
                !found -> Outcome(nowMs, false, 0, name, "the backup holds no database")
                else -> {
                    mergeStagedWalForProbe(db)
                    if (!backupDatabaseIntegrityOk(db)) {
                        Outcome(nowMs, false, 0, name, "the database failed its integrity check")
                    } else {
                        val openFailure = try {
                            openAtCurrentSchema(db)
                            null
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "restore test of $name: the database does not open at the current schema", e)
                            e
                        }
                        if (openFailure != null) {
                            Outcome(
                                nowMs, false, 0, name,
                                "the database does not open at the current schema (${openFailure.message ?: openFailure.javaClass.simpleName})",
                            )
                        } else {
                            Outcome(nowMs, true, chatCount(db), name)
                        }
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "restore test of $name failed", e)
            Outcome(nowMs, false, 0, name, e.message ?: e.javaClass.simpleName)
        } finally {
            scratch.deleteRecursively()
        }
    }

    /**
     * What a restore does to a staged database before it is installed (BackupManager.stageRestore):
     * normalize, reconcile to the current schema, refuse a newer one, and let Room open it.
     */
    private fun openLikeARestore(context: Context, db: File) {
        DatabaseBackup.normalize(context, db)
        me.rerere.rikkahub.data.db.ImportedDatabaseReconciler.reconcileDatabaseFile(db)
        val version = DatabaseBackup.readSqliteUserVersion(db)
        check(version == null || version <= me.rerere.rikkahub.data.db.DATABASE_SCHEMA_VERSION) {
            "it is from a newer version of the app (schema $version)"
        }
        val room = me.rerere.rikkahub.data.db.AppDatabaseFactory.create(context, db.absolutePath)
        try {
            check(room.openHelper.writableDatabase.isOpen) { "Room could not open it" }
        } finally {
            room.close()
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

    /**
     * The week's one result when more than one copy was tested (the newest snapshot and the
     * newest safe backup): the first that failed, else the last one tested.
     */
    fun verdict(outcomes: List<Outcome>): Outcome? = outcomes.firstOrNull { !it.ok } ?: outcomes.lastOrNull()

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

package me.rerere.rikkahub.data.db

import android.content.Context
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import io.requery.android.database.sqlite.SQLiteDatabase
import io.requery.android.database.sqlite.SQLiteDatabaseConfiguration
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.sync.BACKUP_MANIFEST_ENTRY
import me.rerere.rikkahub.data.sync.BackupManifest
import me.rerere.rikkahub.data.sync.DatabaseBackup
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val TAG = "CorruptDatabase"

/**
 * A damaged chat database is set aside, never deleted.
 *
 * Requery's helper hands every SQLITE_CORRUPT (a bad page, a malformed FTS index) to the open
 * helper callback, and the androidx default `onCorruption` deletes the database file; Room then
 * quietly creates an empty one, and every chat and memory is gone. Here the file and its
 * -wal / -shm / -journal companions move to `no_backup/corrupt-db/<name>-<time>/`, a note is
 * left, and the next screen the owner sees tells him to restore a backup (RouteActivity).
 *
 * Damage in the search index alone does not cost him the database: a quick check on a separate
 * read-only connection decides, and when only `message_fts` is hurt the file stays open where it
 * is and the app rebuilds the index ([onSearchIndexDamaged]).
 */
internal object CorruptDatabaseQuarantine {
    const val DIR = "corrupt-db"
    private const val NOTICE = "notice"
    private const val SEARCH_INDEX_REPAIR = "fts-repair-pending"
    private const val SEARCH_INDEX_REPAIR_WINDOW_MS = 10 * 60_000L
    private val COMPANION_SUFFIXES = listOf("", "-wal", "-shm", "-journal")
    private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneId.systemDefault())
    private val MANIFEST_JSON = Json { encodeDefaults = false }

    fun root(context: Context): File = File(context.noBackupFilesDir, DIR)

    /** Run when a reported corruption is in the search index only; the app rebuilds it in place. */
    @Volatile
    var onSearchIndexDamaged: (() -> Unit)? = null

    /** [base] with a callback whose corruption handler sets the database aside. Live database only. */
    fun openHelperFactory(context: Context, base: SupportSQLiteOpenHelper.Factory): SupportSQLiteOpenHelper.Factory {
        val root = root(context)
        return withCallback(base) { QuarantiningCallback(it, root, check = { path -> quickCheck(context, path) }) }
    }

    /**
     * [base] whose corruption handler only logs. For a set-aside copy being read for its chats:
     * the default closes and deletes it at the first damaged page, which would end the merge.
     */
    fun keepOpenFactory(base: SupportSQLiteOpenHelper.Factory): SupportSQLiteOpenHelper.Factory =
        withCallback(base) { KeepOpenOnCorruptionCallback(it) }

    private fun withCallback(
        base: SupportSQLiteOpenHelper.Factory,
        wrap: (SupportSQLiteOpenHelper.Callback) -> SupportSQLiteOpenHelper.Callback,
    ): SupportSQLiteOpenHelper.Factory = object : SupportSQLiteOpenHelper.Factory {
        override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
            base.create(
                SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
                    .name(configuration.name)
                    .callback(wrap(configuration.callback))
                    .noBackupDirectory(configuration.useNoBackupDirectory)
                    .allowDataLossOnRecovery(configuration.allowDataLossOnRecovery)
                    .build(),
            )
    }

    /**
     * The set-aside database in [folderName] as an archive the Backup Browser can open
     * (`temp_browse_salvage_<time>.zip` in the cache; the browser deletes it on exit and the launch
     * sweep takes a leftover), or null when the folder holds no database. The folder is only read.
     */
    fun salvageArchive(context: Context, folderName: String): File? =
        salvageArchive(File(root(context), folderName), context.cacheDir)

    internal fun salvageArchive(folder: File, cacheDir: File, nowMs: Long = System.currentTimeMillis()): File? {
        val database = File(folder, SQLiteConfiguration.DATABASE_NAME)
        if (!database.isFile || database.length() == 0L) return null
        val wal = File(folder, SQLiteConfiguration.DATABASE_NAME + "-wal")
        val target = File(cacheDir, "temp_browse_salvage_$nowMs.zip")
        try {
            FileOutputStream(target).use { out ->
                ZipOutputStream(out.buffered()).use { zip ->
                    zip.setLevel(Deflater.BEST_SPEED)
                    zip.putNextEntry(ZipEntry(DatabaseBackup.ARCHIVE_DATABASE))
                    database.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                    if (wal.isFile && wal.length() > 0L) {
                        zip.putNextEntry(ZipEntry(DatabaseBackup.WAL))
                        wal.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                    zip.putNextEntry(ZipEntry(BACKUP_MANIFEST_ENTRY))
                    val manifest = BackupManifest(createdAtEpochMs = database.lastModified(), includesDatabase = true)
                    zip.write(MANIFEST_JSON.encodeToString(BackupManifest.serializer(), manifest).toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
            return target
        } catch (e: Throwable) {
            target.delete()
            throw e
        }
    }

    /**
     * Moves [dbFile] and its companion files into a new folder under [root] and leaves a note for
     * the owner. Returns the folder, or null when nothing moved. Never deletes: a file that will
     * not move stays where it is.
     */
    fun quarantine(dbFile: File, root: File, nowMs: Long = System.currentTimeMillis()): File? {
        val sources = COMPANION_SUFFIXES.map { File(dbFile.path + it) }.filter { it.exists() }
        if (sources.isEmpty()) return null
        var target = File(root, "${dbFile.name}-${STAMP.format(Instant.ofEpochMilli(nowMs))}")
        // Never move onto an earlier set-aside copy: a rename over a file replaces it.
        if (target.exists()) target = File(root, "${target.name}-${System.nanoTime()}")
        if (!target.mkdirs()) {
            Log.e(TAG, "could not create ${target.path}; the damaged database stays where it is")
            return null
        }
        var moved = 0
        for (source in sources) {
            if (source.renameTo(File(target, source.name))) {
                moved++
            } else {
                Log.e(TAG, "could not move ${source.path} aside; it stays where it is")
            }
        }
        if (moved == 0) return null
        try {
            File(root, NOTICE).writeText(target.name, Charsets.UTF_8)
        } catch (e: IOException) {
            Log.e(TAG, "could not leave the note about ${target.name}", e)
        }
        Log.e(TAG, "damaged database set aside in ${target.path} ($moved files, nothing deleted)")
        return target
    }

    /** Every quick-check line is "ok" or names the search index: the chats themselves are whole. */
    internal fun onlySearchIndexHurt(lines: List<String>): Boolean =
        lines.isNotEmpty() && lines.all { it.equals("ok", true) || it.contains("message_fts", true) }

    /** `PRAGMA quick_check` of [path] through its own read-only connection, or null when it cannot run. */
    internal fun quickCheck(context: Context, path: String): List<String>? =
        runCatching { runQuickCheck(context, path) }.onFailure { Log.w(TAG, "quick check of $path could not run", it) }.getOrNull()

    private fun runQuickCheck(context: Context, path: String): List<String> {
        val config = SQLiteConfiguration.configure(context, SQLiteDatabaseConfiguration(path, SQLiteDatabase.OPEN_READONLY))
        // Our own handler: requery's default one DELETES a file it finds corrupt.
        return SQLiteDatabase.openDatabase(config, null) { error("corrupt") }.use { db ->
            db.query("PRAGMA quick_check(20)").use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        }
    }

    /** Notes that the search index needs rebuilding; it stays noted until the rebuild clears it. */
    internal fun markSearchIndexRepair(root: File, nowMs: Long = System.currentTimeMillis()) {
        try {
            root.mkdirs()
            File(root, SEARCH_INDEX_REPAIR).writeText(nowMs.toString(), Charsets.UTF_8)
        } catch (e: IOException) {
            Log.e(TAG, "could not note the search index repair", e)
        }
    }

    /** A repair was noted in the last ten minutes: further reports are the same damage. */
    internal fun searchIndexRepairPending(root: File, nowMs: Long = System.currentTimeMillis()): Boolean {
        val markedAt = try {
            File(root, SEARCH_INDEX_REPAIR).takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim()?.toLongOrNull()
        } catch (e: IOException) {
            null
        } ?: return false
        return nowMs - markedAt in 0 until SEARCH_INDEX_REPAIR_WINDOW_MS
    }

    fun searchIndexRepairMarked(context: Context): Boolean = File(root(context), SEARCH_INDEX_REPAIR).isFile

    fun clearSearchIndexRepair(context: Context) {
        val marker = File(root(context), SEARCH_INDEX_REPAIR)
        if (marker.exists() && !marker.delete()) Log.w(TAG, "could not clear the search index repair note")
    }

    /** The folder of a set-aside database the owner has not been told about yet, or null. */
    fun pendingNotice(context: Context): String? = pendingNotice(root(context))

    internal fun pendingNotice(root: File): String? {
        val note = File(root, NOTICE)
        if (!note.isFile) return null
        return try {
            note.readText(Charsets.UTF_8).trim().ifEmpty { null }
        } catch (e: IOException) {
            Log.w(TAG, "could not read the damaged-database note", e)
            null
        }
    }

    /** A merge from the set-aside copy ends the notice only when it brought chats back and none failed. */
    internal fun mergeEndsNotice(imported: Int, failed: Int): Boolean = imported > 0 && failed == 0

    /** Clears the notice only while it still names [folder]; a newer damage's notice stays. */
    fun clearNoticeIfFor(context: Context, folder: String): Boolean = clearNoticeIfFor(root(context), folder)

    internal fun clearNoticeIfFor(root: File, folder: String): Boolean {
        if (folder.isEmpty() || pendingNotice(root) != folder) return false
        if (!File(root, NOTICE).delete()) {
            Log.w(TAG, "could not clear the damaged-database note")
            return false
        }
        return true
    }

    /** The owner has seen the notice. Only the note goes; the set-aside files stay. */
    fun clearNotice(context: Context) {
        val note = File(root(context), NOTICE)
        if (note.exists() && !note.delete()) Log.w(TAG, "could not clear the damaged-database note")
    }
}

/** Room's callback, except that corruption only logs: the copy stays open for the reads that still work. */
internal class KeepOpenOnCorruptionCallback(
    private val delegate: SupportSQLiteOpenHelper.Callback,
) : SupportSQLiteOpenHelper.Callback(delegate.version) {
    override fun onConfigure(db: SupportSQLiteDatabase) = delegate.onConfigure(db)

    override fun onCreate(db: SupportSQLiteDatabase) = delegate.onCreate(db)

    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
        delegate.onUpgrade(db, oldVersion, newVersion)

    override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
        delegate.onDowngrade(db, oldVersion, newVersion)

    override fun onOpen(db: SupportSQLiteDatabase) = delegate.onOpen(db)

    override fun onCorruption(db: SupportSQLiteDatabase) {
        Log.w(TAG, "the damaged copy at ${db.path} reported more damage; it stays open for what still reads")
    }
}

/** The open helper callback, except that corruption sets the database aside instead of deleting it. */
internal class QuarantiningCallback(
    private val delegate: SupportSQLiteOpenHelper.Callback,
    private val quarantineRoot: File,
    /** The quick-check lines for a database path, or null when the check cannot run. */
    private val check: (String) -> List<String>? = { null },
) : SupportSQLiteOpenHelper.Callback(delegate.version) {
    override fun onConfigure(db: SupportSQLiteDatabase) = delegate.onConfigure(db)

    override fun onCreate(db: SupportSQLiteDatabase) = delegate.onCreate(db)

    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
        delegate.onUpgrade(db, oldVersion, newVersion)

    override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
        delegate.onDowngrade(db, oldVersion, newVersion)

    override fun onOpen(db: SupportSQLiteDatabase) = delegate.onOpen(db)

    override fun onCorruption(db: SupportSQLiteDatabase) {
        val path = db.path
        // A file that could not even open is never just its search index: the open would retry and fail again.
        if (!path.isNullOrEmpty() && path != ":memory:" && db.isOpen && searchIndexOnly(path)) {
            Log.e(TAG, "corruption reported by sqlite on $path is in the search index only: it stays, the index is rebuilt")
            runCatching { CorruptDatabaseQuarantine.onSearchIndexDamaged?.invoke() }
                .onFailure { Log.e(TAG, "could not start the search index repair", it) }
            return
        }
        Log.e(TAG, "corruption reported by sqlite on $path: setting it aside, not deleting it")
        try {
            db.close()
        } catch (e: Exception) {
            Log.w(TAG, "closing the damaged database failed; moving it anyway", e)
        }
        if (path.isNullOrEmpty() || path == ":memory:") return
        CorruptDatabaseQuarantine.quarantine(File(path), quarantineRoot)
    }

    /** A repair is already noted (not checked again, so the window never slides), or the check says only the index is hurt. */
    private fun searchIndexOnly(path: String): Boolean {
        if (CorruptDatabaseQuarantine.searchIndexRepairPending(quarantineRoot)) return true
        val lines = check(path) ?: return false
        if (!CorruptDatabaseQuarantine.onlySearchIndexHurt(lines)) return false
        CorruptDatabaseQuarantine.markSearchIndexRepair(quarantineRoot)
        return true
    }
}

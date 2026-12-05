package me.rerere.rikkahub.data.sync

import android.util.Log
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A copy of the database taken before Room upgrades it. Migrations run on the only copy, and
 * going back to an older build means an uninstall, so a migration that saved something wrong
 * had no undo but an auto snapshot that could be days old. Called at boot, before the restore
 * gate opens: every database user waits on that gate, so the file is closed while it is read.
 *
 * The copy is a normal restorable backup (database, its WAL, a manifest) named
 * `pre_upgrade_<stamp>_v<old version>.zip` beside the auto snapshots, so the snapshot browser
 * lists it and restore takes it like any other. The newest [KEEP] are kept.
 */
internal object PreUpgradeSnapshot {
    const val PREFIX = AutoSnapshotPolicy.PRE_UPGRADE_PREFIX
    const val KEEP = 2

    private const val TAG = "PreUpgradeSnapshot"
    private val NAME_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
    private val json = Json { encodeDefaults = false }

    /**
     * Copies [databaseFile] into [directory] when its header says an older schema than
     * [currentVersion], once per old version. Returns the copy, or null when none was needed or
     * it could not be made safely (no space, the file changed while it was read).
     */
    // Only a go/no-go check on space; nothing here allocates on the strength of it.
    @android.annotation.SuppressLint("UsableSpace")
    fun keepIfUpgrading(
        databaseFile: File,
        directory: File,
        currentVersion: Int,
        now: LocalDateTime,
        freeBytes: (File) -> Long = { it.usableSpace },
    ): File? {
        // A stale WAL header can read older than the real schema; at worst that costs one extra
        // copy for that version, never a missed one.
        val onDisk = DatabaseBackup.readSqliteUserVersion(databaseFile) ?: return null
        if (onDisk <= 0 || onDisk >= currentVersion) return null
        directory.mkdirs()
        val suffix = "_v$onDisk.zip"
        if (directory.listFiles().orEmpty().any { it.name.startsWith(PREFIX) && it.name.endsWith(suffix) }) return null
        val wal = File(databaseFile.path + "-wal")
        val needed = (databaseFile.length() + wal.length()) * 6 / 5
        if (freeBytes(directory) < needed) {
            Log.w(TAG, "not enough space for a pre-upgrade copy (${needed} bytes needed)")
            return null
        }
        val sizeBefore = databaseFile.length()
        val modifiedBefore = databaseFile.lastModified()
        val temp = File(directory, ".pre_upgrade.tmp")
        try {
            FileOutputStream(temp).use { out ->
                ZipOutputStream(out.buffered()).use { zip ->
                    zip.setLevel(Deflater.BEST_SPEED)
                    zip.putNextEntry(ZipEntry(DatabaseBackup.ARCHIVE_DATABASE))
                    databaseFile.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                    if (wal.isFile && wal.length() > 0L) {
                        zip.putNextEntry(ZipEntry(DatabaseBackup.WAL))
                        wal.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                    zip.putNextEntry(ZipEntry(BACKUP_MANIFEST_ENTRY))
                    val manifest = BackupManifest(
                        createdAtEpochMs = System.currentTimeMillis(),
                        includesDatabase = true,
                    )
                    zip.write(json.encodeToString(BackupManifest.serializer(), manifest).toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                    zip.finish()
                    zip.flush()
                    out.fd.sync()
                }
            }
            if (databaseFile.length() != sizeBefore || databaseFile.lastModified() != modifiedBefore) {
                Log.w(TAG, "database changed while it was copied; pre-upgrade copy discarded")
                temp.delete()
                return null
            }
            val target = File(directory, PREFIX + now.format(NAME_FORMAT) + suffix)
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            AutoSnapshotPolicy.selectForDeletion(directory.listFiles().orEmpty().toList(), KEEP, PREFIX)
                .forEach { stale -> if (!stale.delete()) Log.w(TAG, "could not prune ${stale.name}") }
            Log.i(TAG, "kept a copy of the v$onDisk database before upgrading to v$currentVersion: ${target.name}")
            return target
        } finally {
            temp.delete()
        }
    }
}

package me.rerere.rikkahub.data.sync

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.secure.AndroidKeystoreSecretKeyProvider
import me.rerere.rikkahub.data.datastore.secure.PrefsFileCipher
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import okio.Buffer
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit

/**
 * Runs one automatic local quick snapshot when the schedule says it is due. The snapshot
 * is settings + database only (never files or credentials), written under
 * `noBackupFilesDir/backups/auto/` with a timestamped name; old ones beyond the retention
 * count are pruned. The last-run timestamp only advances on success, so a failed run
 * retries on the next app start. The backup-reminder timestamp is deliberately NOT
 * touched - a silent snapshot should not silence the explicit reminder.
 *
 * Security round: the archive carries a full Room-DB copy (SSH host secrets, every
 * conversation), so it lives under noBackupFilesDir where the `no_backup` path segment is
 * already denied by the file tools, the egress tools and the web file server. The old
 * location (files/backups) is additionally denied by segment and migrated on first run.
 */
object AutoSnapshotRunner {

    private const val TAG = "AutoSnapshot"

    /** Unique work name for the background auto-snapshot scheduler (10-BG-05). */
    const val WORK_NAME = "auto_snapshot"

    /** S11: the same snapshot without the charger, once it is [AutoSnapshotPolicy.UNCHARGED_AFTER_MS] late. */
    const val UNCHARGED_WORK_NAME = "auto_snapshot_uncharged"

    /** One snapshot at a time: the charging work and the late one can both find it due. */
    private val runLock = kotlinx.coroutines.sync.Mutex()

    /**
     * Runs the snapshot when due and returns the stamp the scheduler should arm from:
     * - not due yet -> the stored last-run stamp (re-arm at the remaining delay)
     * - snapshot succeeded -> the NEW last-run stamp
     * - snapshot failed (or the outcome threw) -> null; the caller should NOT re-arm: the other
     *   pending request (charging or uncharged) retries, and the next launch re-arms both
     *   (timestamp advances only on success).
     */
    suspend fun runIfDue(
        context: Context,
        backupManager: BackupManager,
        settingsStore: SettingsStore,
    ): Long? = withContext(Dispatchers.IO) { runLock.withLock {
        val settings = settingsStore.settingsFlowRaw.first()
        if (!AutoSnapshotPolicy.isDue(
                enabled = settings.autoSnapshotEnabled,
                lastRunAtEpochMs = settings.autoSnapshotLastRunAt,
                nowEpochMs = System.currentTimeMillis(),
                intervalDays = settings.autoSnapshotIntervalDays,
            )
        ) {
            return@withContext settings.autoSnapshotLastRunAt
        }
        val outcome = runCatching {
            val directory = snapshotDirectory(context.noBackupFilesDir).apply { mkdirs() }
            migrateLegacySnapshots(legacy = snapshotDirectory(context.filesDir), target = directory)
            // Wire-up round - auto snapshots stay db+settings only; workspace files are
            // deliberately excluded here (user-opt-in via the manual export/sync toggles).
            val archive = backupManager.createBackup(includeDatabase = true, includeFiles = false)
            val target = File(directory, AutoSnapshotPolicy.fileName(LocalDateTime.now()))
            if (!archive.renameTo(target)) {
                archive.copyTo(target, overwrite = true)
                archive.delete()
            }
            AutoSnapshotPolicy
                .selectForPruning(directory.listFiles().orEmpty().toList(), target, settings.autoSnapshotKeep)
                .forEach { stale ->
                    if (!stale.delete()) {
                        Log.w(TAG, "Could not prune old snapshot ${stale.name}")
                    }
                }
        }
        outcome.onFailure {
            Log.w(TAG, "Auto snapshot failed", it)
        }
        if (outcome.isFailure) {
            return@withContext null
        }
        val stamp = System.currentTimeMillis()
        settingsStore.update { current ->
            current.copy(autoSnapshotLastRunAt = stamp)
        }
        stamp
    } }

    /**
     * L10 10-BG-05 - (re-)arm the background auto-snapshot. Cancels the pending work when
     * the feature is off; otherwise enqueues a one-shot at the due time (zero delay = due
     * now). Called at every launch and by the worker after each successful run, so the
     * chain survives process death and the snapshot happens even when the app stays closed.
     *
     * S11: that one-shot waits for the charger, so the backup zip is never built while he uses
     * the phone; a second one under [UNCHARGED_WORK_NAME] takes it without the charger once it
     * is two days late, so a phone that is rarely charged still gets its snapshot. Whichever
     * runs first takes it; the other then finds it not due.
     */
    fun scheduleNext(
        context: Context,
        enabled: Boolean,
        lastRunAtEpochMs: Long,
        intervalDays: Int,
    ) {
        val workManager = WorkManager.getInstance(context)
        val delayMs = AutoSnapshotPolicy.scheduleDelayMs(
            enabled = enabled,
            lastRunAtEpochMs = lastRunAtEpochMs,
            nowEpochMs = System.currentTimeMillis(),
            intervalDays = intervalDays,
        )
        val unchargedDelayMs = AutoSnapshotPolicy.unchargedDelayMs(
            enabled = enabled,
            lastRunAtEpochMs = lastRunAtEpochMs,
            nowEpochMs = System.currentTimeMillis(),
            intervalDays = intervalDays,
        )
        if (delayMs == null || unchargedDelayMs == null) {
            workManager.cancelUniqueWork(WORK_NAME)
            workManager.cancelUniqueWork(UNCHARGED_WORK_NAME)
            return
        }
        val request = OneTimeWorkRequestBuilder<me.rerere.rikkahub.service.AutoSnapshotWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            // S11 - a full backup zip: taken while the phone charges, never while he uses it.
            .setConstraints(SNAPSHOT_CONSTRAINTS)
            .build()
        workManager.enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        val uncharged = OneTimeWorkRequestBuilder<me.rerere.rikkahub.service.AutoSnapshotWorker>()
            .setInitialDelay(unchargedDelayMs, TimeUnit.MILLISECONDS)
            .build()
        // A first snapshot has no due time to count the two days from: its uncharged request is
        // kept from the first arming (KEEP), so the re-arm at every launch cannot push it out for good.
        val unchargedPolicy = if (lastRunAtEpochMs <= 0L) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE
        workManager.enqueueUniqueWork(UNCHARGED_WORK_NAME, unchargedPolicy, uncharged)
    }

    /** When the auto snapshot may run: on the charger (S11; [UNCHARGED_WORK_NAME] is the late fallback). */
    internal val SNAPSHOT_CONSTRAINTS: androidx.work.Constraints = androidx.work.Constraints.Builder()
        .setRequiresCharging(true)
        .build()

    /** The directory snapshots are written to, under an app-internal base (noBackupFilesDir). */
    internal fun snapshotDirectory(base: File): File = File(base, "backups/auto")

    /**
     * Newest-first snapshot listing for the in-app snapshot browser
     * (Settings → Backup). Only real snapshot files (the `auto_`, `pre_restore_` and
     * `pre_upgrade_` prefixes) are listed; the browser never shows foreign files.
     */
    internal fun listSnapshots(directory: File): List<File> =
        directory.listFiles()
            ?.filter {
                it.isFile && (it.name.startsWith(AutoSnapshotPolicy.FILE_PREFIX) ||
                    it.name.startsWith(AutoSnapshotPolicy.PRE_RESTORE_PREFIX) ||
                    it.name.startsWith(AutoSnapshotPolicy.PRE_UPGRADE_PREFIX))
            }
            ?.sortedByDescending { AutoSnapshotPolicy.stampOf(it.name) }
            ?: emptyList()

    /**
     * Moves [archive] into [directory] as a pre-restore snapshot and keeps the newest
     * [AutoSnapshotPolicy.PRE_RESTORE_KEEP] of them plus every one younger than
     * [AutoSnapshotPolicy.PRE_RESTORE_KEEP_DAYS] days. Auto retention matches `auto_` only,
     * so neither kind ever prunes the other.
     */
    internal fun storePreRestoreSnapshot(archive: File, directory: File, now: LocalDateTime): File {
        directory.mkdirs()
        val target = File(directory, AutoSnapshotPolicy.preRestoreFileName(now))
        if (!archive.renameTo(target)) {
            archive.copyTo(target, overwrite = true)
            archive.delete()
        }
        AutoSnapshotPolicy
            .preRestoreToDelete(directory.listFiles().orEmpty().toList(), now)
            .forEach { stale ->
                if (stale.delete()) {
                    // Only with its zip: a copy that stays keeps the keys its undo needs.
                    sealedStoresDir(stale).deleteRecursively()
                } else {
                    Log.w(TAG, "Could not prune old pre-restore snapshot ${stale.name}")
                }
            }
        return target
    }

    /**
     * The Keystore-sealed DataStore files a pre-restore copy keeps beside it (all under
     * `files/datastore/<name>.preferences_pb`): settings with every API key, the Telegram bot,
     * video generation and tool approvals. The zip has the keys masked; these let an undo bring
     * them back. They open only on this install, and live in no_backup like the copy itself.
     */
    internal val SEALED_STORE_NAMES = listOf("settings", "telegram_bot", "video_gen", "tool_approval")

    /** `pre_restore_<time>.zip` -> its sibling `pre_restore_<time>.keys` folder. */
    internal fun sealedStoresDir(snapshot: File) = File(snapshot.parentFile, snapshot.nameWithoutExtension + ".keys")

    /** The stores written with [PrefsFileCipher]; tool_approval is a plain preferences file. */
    private val ENCRYPTED_SEALED_STORES = setOf("settings", "telegram_bot", "video_gen")

    /**
     * Copies the sealed stores beside [snapshot]; returns how many were kept. Each copy goes
     * through a synced temp file and a rename, so a full disk or a power cut leaves either the
     * whole store or none of it, never a cut-off file.
     */
    internal fun keepSealedStores(snapshot: File, datastoreDir: File): Int {
        val dir = sealedStoresDir(snapshot).apply { mkdirs() }
        return SEALED_STORE_NAMES.count { name ->
            val src = File(datastoreDir, "$name.preferences_pb")
            src.isFile && copyDurably(src, File(dir, src.name))
        }
    }

    private fun copyDurably(src: File, target: File): Boolean {
        val temporary = File(target.parentFile, target.name + ".tmp")
        return runCatching { syncedCopyThenMove(src, temporary, target) }
            .onFailure {
                // android.util.Log is not mocked on the JVM, where this runs in tests.
                runCatching { Log.w(TAG, "Could not keep ${src.name} beside the pre-restore copy", it) }
                temporary.delete()
            }
            .isSuccess
    }

    private fun syncedCopyThenMove(src: File, temporary: File, target: File) {
        src.inputStream().use { input ->
            FileOutputStream(temporary).use { output ->
                input.copyTo(output)
                output.fd.sync()
            }
        }
        Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /**
     * The sealed stores in [dir] an undo may install: each only when [opens] says it reads back
     * now. One that does not is left out, and without the settings store the archive's own
     * settings.json is what the undo restores.
     */
    internal suspend fun stageableSealedStores(dir: File, opens: suspend (name: String, bytes: ByteArray) -> Boolean): List<File> =
        SEALED_STORE_NAMES.mapNotNull { name ->
            val file = File(dir, "$name.preferences_pb")
            file.takeIf { stored ->
                stored.isFile && stored.length() > 0L && runCatching { opens(name, stored.readBytes()) }
                    .onFailure { if (it is CancellationException) throw it }
                    .onFailure { runCatching { Log.w(TAG, "Sealed store $name could not be checked; the undo leaves it out", it) } }
                    .getOrDefault(false)
            }
        }

    /**
     * True when a sealed store reads back on this install: not empty; for the encrypted ones
     * wrapped and opened with the key that already exists ([PrefsFileCipher.unwrap] never makes
     * one); and parsed as preferences. A cut-off copy, garbage or a lost key fails here, so an
     * undo never installs a store the app would set aside for defaults.
     */
    internal suspend fun sealedStoreOpens(
        name: String,
        bytes: ByteArray,
        keys: SecretKeyProvider = AndroidKeystoreSecretKeyProvider,
    ): Boolean {
        if (bytes.isEmpty()) return false
        if (name in ENCRYPTED_SEALED_STORES && !PrefsFileCipher.isWrapped(bytes)) return false
        return runCatching {
            PreferencesSerializer.readFrom(Buffer().write(PrefsFileCipher.unwrap(bytes, keys)))
        }.onFailure { if (it is CancellationException) throw it }
            .onFailure { runCatching { Log.w(TAG, "Sealed store $name does not read back on this install", it) } }
            .isSuccess
    }

    /**
     * Moves snapshots written before the security round (files/backups/auto) into the new
     * location. Best-effort per file - a failed move leaves the old file in place, where
     * the path guards refuse it (`backups` is a denied segment). Never deletes data; an
     * existing target file wins so a partial move can never overwrite a newer archive.
     */
    internal fun migrateLegacySnapshots(legacy: File, target: File) {
        val files = legacy.listFiles()?.filter { it.isFile } ?: return
        for (file in files) {
            val moved = File(target, file.name)
            if (moved.exists()) continue
            val ok = runCatching { file.renameTo(moved) }.getOrDefault(false)
            if (!ok) {
                runCatching {
                    file.copyTo(moved, overwrite = false)
                    file.delete()
                }.onFailure { Log.w(TAG, "Could not migrate legacy snapshot ${file.name}", it) }
            }
        }
        runCatching { if (legacy.listFiles()?.isEmpty() == true) legacy.delete() }
    }
}

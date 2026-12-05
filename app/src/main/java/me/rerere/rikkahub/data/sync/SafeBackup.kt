package me.rerere.rikkahub.data.sync

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.secure.AndroidKeystoreSecretKeyProvider
import me.rerere.rikkahub.data.datastore.secure.PrefsFileCipher
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.data.security.CredentialFile
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream
import me.rerere.rikkahub.utils.JsonInstant
import java.time.LocalDateTime
import java.time.temporal.IsoFields
import java.time.YearMonth
import java.time.format.DateTimeFormatter

private const val TAG = "SafeBackup"

internal const val SAFE_BACKUP_PREFIX = "axon_safe_"

/** Safe backups written before the rename; still rotated and restorable. */
internal const val LEGACY_SAFE_BACKUP_PREFIX = "rikkahub_safe_"

/** No successful safe backup for this long while it is on: the worker tells the owner. */
internal const val SAFE_BACKUP_STALE_MS = 3L * 24 * 60 * 60 * 1000

private val SAFE_BACKUP_NAME_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")

internal fun safeBackupName(now: LocalDateTime): String =
    SAFE_BACKUP_PREFIX + now.format(SAFE_BACKUP_NAME_FORMAT) + ".zip"

/** Workspace files a safe backup carries before it starts leaving them out. */
internal const val SAFE_BACKUP_WORKSPACE_CAP_BYTES = 200L * 1024 * 1024

/** Besides the newest [keep]: the newest backup of each of this many recent weeks... */
internal const val SAFE_BACKUP_KEEP_WEEKS = 4

/** ...and of each of this many recent months, so a slow problem still has a good copy behind it. */
internal const val SAFE_BACKUP_KEEP_MONTHS = 6

/**
 * Safe backups to delete: everything except the newest [keep] (at least one), the newest of each
 * of the last [SAFE_BACKUP_KEEP_WEEKS] weeks and of the last [SAFE_BACKUP_KEEP_MONTHS] months.
 * Only this app's files are touched, and a name whose date cannot be read is never deleted.
 * Keeping by date alone meant three days after a bad day every copy held the bad data.
 */
internal fun safeBackupsToDelete(names: List<String>, keep: Int): List<String> {
    val dated = names
        .filter { (it.startsWith(SAFE_BACKUP_PREFIX) || it.startsWith(LEGACY_SAFE_BACKUP_PREFIX)) && it.endsWith(".zip") }
        .mapNotNull { name ->
            val stamp = name.removePrefix(SAFE_BACKUP_PREFIX).removePrefix(LEGACY_SAFE_BACKUP_PREFIX).removeSuffix(".zip")
            runCatching { LocalDateTime.parse(stamp, SAFE_BACKUP_NAME_FORMAT) }
                .onFailure { Log.w(TAG, "safe backup $name has no readable date; kept") }
                .getOrNull()
                ?.let { name to it }
        }
        .sortedByDescending { it.second }
    val kept = HashSet<String>()
    dated.take(keep.coerceAtLeast(1)).forEach { kept += it.first }
    dated.distinctBy { (_, at) -> at.get(IsoFields.WEEK_BASED_YEAR) * 100 + at.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR) }
        .take(SAFE_BACKUP_KEEP_WEEKS)
        .forEach { kept += it.first }
    dated.distinctBy { (_, at) -> YearMonth.from(at) }
        .take(SAFE_BACKUP_KEEP_MONTHS)
        .forEach { kept += it.first }
    return dated.map { it.first }.filter { it !in kept }
}

/** The `yyyyMMdd_HHmmss` part of a safe backup's name, or null for a name that is not one. */
internal fun safeBackupStamp(name: String): String? =
    name.takeIf { (it.startsWith(SAFE_BACKUP_PREFIX) || it.startsWith(LEGACY_SAFE_BACKUP_PREFIX)) && it.endsWith(".zip") }
        ?.removePrefix(SAFE_BACKUP_PREFIX)?.removePrefix(LEGACY_SAFE_BACKUP_PREFIX)?.removeSuffix(".zip")

/** What the last good safe backup held, to compare the next one against. */
internal data class SafeBackupBaseline(val chats: Int, val bytes: Long)

/**
 * True when a new backup holds far less than the last good one: a fifth fewer chats (of at
 * least ten), or under half the size (of at least 1 MB). Such a backup is still written, but
 * the older copies are kept: it is more likely a loss than a cleanup.
 */
internal fun safeBackupShrank(previous: SafeBackupBaseline?, chats: Int, bytes: Long): Boolean {
    if (previous == null) return false
    val fewerChats = previous.chats >= 10 && chats * 5 < previous.chats * 4
    val smaller = previous.bytes >= 1_000_000L && bytes * 2 < previous.bytes
    return fewerChats || smaller
}

/** What a run the system stopped before it finished records, so it shows and the alert can fire. */
internal const val SAFE_BACKUP_STOPPED = "Stopped by the phone before it finished; it runs again tonight."

/** The "needs attention" notice is posted at most once a day (the worker and each launch ask). */
internal fun safeBackupAttentionDue(lastPostedAt: Long, now: Long): Boolean =
    now - lastPostedAt >= SAFE_BACKUP_ATTENTION_EVERY_MS || now < lastPostedAt

private const val SAFE_BACKUP_ATTENTION_EVERY_MS = 24L * 60 * 60 * 1000

/** The last run failed, or nothing has succeeded for three days, while the backup is on. */
internal fun safeBackupNeedsAttention(settings: Settings, now: Long): Boolean =
    settings.safeBackupEnabled &&
        (settings.safeBackupLastError.isNotBlank() || now - settings.safeBackupLastSuccessAt >= SAFE_BACKUP_STALE_MS)

/**
 * Since when launch has seen the backup switched on with no run yet (no success, no error):
 * [stored], or [now] the first time. 0 once it has run or is off.
 */
internal fun safeBackupUnstartedSince(settings: Settings, stored: Long, now: Long): Long =
    if (settings.safeBackupEnabled && settings.safeBackupLastSuccessAt == 0L && settings.safeBackupLastError.isBlank()) {
        if (stored > 0L) stored else now
    } else {
        0L
    }

/**
 * Whether launch warns: a backup that has run follows [safeBackupNeedsAttention]; one that
 * never ran ([unstartedSince] > 0) only once it has stayed that way for [SAFE_BACKUP_STALE_MS],
 * so turning it on does not warn before the first night, and one that never runs still does.
 */
internal fun safeBackupLaunchWarns(settings: Settings, unstartedSince: Long, now: Long): Boolean =
    safeBackupNeedsAttention(settings, now) && (unstartedSince == 0L || now - unstartedSince >= SAFE_BACKUP_STALE_MS)

/**
 * The safe-backup passphrase, sealed with the device key in no_backup/safe_backup_pass.enc.
 * It is never part of [Settings], so no backup or settings export can carry it.
 */
class SafeBackupPassphraseStore internal constructor(
    private val file: File,
    private val keys: SecretKeyProvider,
) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "safe_backup_pass.enc"), AndroidKeystoreSecretKeyProvider)

    private val credential = CredentialFile(file)

    fun isSet(): Boolean = file.isFile

    /** The passphrase; null when none is set or it can't be opened right now. */
    fun read(): CharArray? = credential.read(
        decode = { bytes -> PrefsFileCipher.unwrap(bytes, keys).toString(Charsets.UTF_8).toCharArray() },
        empty = { null },
    )

    /** Whether [candidate] is the stored passphrase; null when none can be read right now. */
    fun matches(candidate: CharArray): Boolean? {
        val stored = read() ?: return null
        val a = String(stored).toByteArray(Charsets.UTF_8)
        val b = String(candidate).toByteArray(Charsets.UTF_8)
        return try {
            java.security.MessageDigest.isEqual(a, b)
        } finally {
            stored.fill('\u0000')
            a.fill(0)
            b.fill(0)
        }
    }

    fun write(passphrase: CharArray) {
        val plain = String(passphrase).toByteArray(Charsets.UTF_8)
        try {
            credential.write(PrefsFileCipher.wrap(plain, keys))
        } finally {
            plain.fill(0)
        }
    }
}

/** Where safe backups go: the picked phone folder in the app, a plain directory in tests. */
internal interface SafeBackupFolder {
    fun names(): List<String>
    fun write(name: String, source: File)
    fun delete(name: String): Boolean
    /** Size of [name] as stored, or null when it cannot be read back. */
    fun length(name: String): Long?
}

/** A folder picked with the system folder picker (a persisted SAF tree grant). */
internal class DocumentTreeFolder(private val context: Context, treeUri: Uri) : SafeBackupFolder {
    private val tree = DocumentFile.fromTreeUri(context, treeUri)?.takeIf { it.isDirectory }
        ?: throw IOException("the backup folder is not there any more")

    override fun names(): List<String> = tree.listFiles().mapNotNull { it.name }

    override fun write(name: String, source: File) {
        val document = tree.createFile("application/zip", name) ?: throw IOException("could not create $name")
        try {
            val output = context.contentResolver.openOutputStream(document.uri, "w")
                ?: throw IOException("could not open $name")
            output.use { out -> source.inputStream().use { it.copyTo(out) } }
        } catch (e: Exception) {
            runCatching { document.delete() }
                .onFailure { Log.w(TAG, "could not remove the partial ${document.name}", it) }
            throw e
        }
    }

    override fun delete(name: String): Boolean = tree.findFile(name)?.delete() == true

    override fun length(name: String): Long? = tree.findFile(name)?.length()
}

/**
 * A written safe backup: its file name, the chats it holds and its size, all checked.
 * [keptOlder] is true when it shrank sharply against the baseline and no old copy was deleted.
 */
internal data class SafeBackupResult(val name: String, val chats: Int, val bytes: Long, val keptOlder: Boolean = false)

/**
 * Opens an encrypted backup with [passphrase] and reads every entry to the end, so a bad
 * cipher, a cut-off file or a corrupt entry (CRC) fails here instead of on the day it is
 * needed. Returns the number of chats its manifest lists. The scratch copy is always deleted.
 */
internal fun verifySafeBackup(encrypted: File, passphrase: CharArray): Int {
    val opened = File.createTempFile("safe-verify-", ".zip", encrypted.parentFile)
    try {
        BackupCipher.decrypt(encrypted, opened, passphrase)
        var chats = 0
        var hasDatabase = false
        val buffer = ByteArray(64 * 1024)
        ZipInputStream(opened.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == BACKUP_MANIFEST_ENTRY) {
                    chats = decodeBackupManifest(JsonInstant, zip.readBytes())
                        ?.let { maxOf(it.conversationCount, it.conversations.size) } ?: 0
                } else {
                    if (entry.name == DatabaseBackup.ARCHIVE_DATABASE) hasDatabase = true
                    while (zip.read(buffer) >= 0) Unit
                }
            }
        }
        if (!hasDatabase) throw IOException("the backup has no chats in it")
        return chats
    } finally {
        opened.delete()
    }
}

/**
 * Encrypts [archive] in place with [passphrase], opens it back up to check it, writes it to
 * [folder], checks the stored copy is complete and then rotates old backups
 * ([safeBackupsToDelete]). A check that fails leaves the older backups alone, and so does a
 * backup that shrank sharply against [previous] ([safeBackupShrank]). [archive] is always
 * deleted, so no plaintext copy of the keys outlives the call.
 */
internal fun writeSafeBackup(
    archive: File,
    passphrase: CharArray,
    folder: SafeBackupFolder,
    keep: Int,
    now: LocalDateTime,
    previous: SafeBackupBaseline? = null,
    lastGoodName: String? = null,
): SafeBackupResult {
    try {
        BackupCipher.encrypt(archive, passphrase)
        val chats = verifySafeBackup(archive, passphrase)
        val name = safeBackupName(now)
        folder.write(name, archive)
        val stored = folder.length(name)
        if (stored != archive.length()) {
            runCatching { folder.delete(name) }.onFailure { Log.w(TAG, "could not remove the incomplete $name", it) }
            throw IOException("the copy in the backup folder is incomplete (${stored ?: 0} of ${archive.length()} bytes)")
        }
        val shrank = safeBackupShrank(previous, chats, stored)
        // While shrunk, only the copies made after the last good one rotate: the good ones
        // stay, and the shrunk ones cannot pile up without bound either.
        val rotating = if (shrank) {
            Log.w(TAG, "safe backup shrank sharply ($chats chats, $stored bytes vs $previous); older copies kept")
            val goodStamp = lastGoodName?.let(::safeBackupStamp)
            if (goodStamp == null) emptyList() else folder.names().filter { (safeBackupStamp(it) ?: "") > goodStamp }
        } else {
            folder.names()
        }
        safeBackupsToDelete(rotating, keep).filter { it != name }.forEach { stale ->
            if (!folder.delete(stale)) Log.w(TAG, "could not delete the old safe backup $stale")
        }
        return SafeBackupResult(name, chats, stored, keptOlder = shrank)
    } finally {
        archive.delete()
    }
}

/** A run that could not start; the message is shown to the owner as-is. */
private class SafeBackupProblem(message: String) : Exception(message)

/**
 * The short message a failed safe backup records in [Settings.safeBackupLastError], or null when
 * the failure must propagate instead (cancellation, and errors the backup cannot explain).
 */
internal fun safeBackupFailureMessage(e: Throwable): String? = when (e) {
    is CancellationException -> null
    is SafeBackupProblem -> e.message ?: "Backup failed."
    is BackupTooLargeException -> "Too big to back up: ${e.reason.lowercase()}."
    is IOException -> "Could not write the backup: ${e.message ?: e::class.simpleName}"
    is Exception -> "Backup failed: ${e.message ?: e::class.simpleName}"
    // The archive is built in memory; when it does not fit, the allocation fails and the
    // half-built backup is released, so this is reportable rather than fatal.
    is OutOfMemoryError -> "Not enough memory on this phone to build the backup."
    else -> null
}

/**
 * The daily safe backup: chats, files and settings including API keys, encrypted with the
 * owner's passphrase and written to a phone folder they picked, so it survives an uninstall.
 * Restoring is the normal Import -> file -> passphrase path. Each outcome lands in
 * [Settings.safeBackupLastSuccessAt] / [Settings.safeBackupLastError] as a short message.
 */
class SafeBackupRunner(
    private val context: Context,
    private val backupManager: BackupManager,
    private val settingsStore: SettingsStore,
    private val passphraseStore: SafeBackupPassphraseStore,
) {
    // The daily run and "Back up now" must not write and prune the folder at the same time.
    private val mutex = Mutex()

    /**
     * Runs one safe backup and records the outcome. Returns the error message, or null on success.
     * A backup that shrank sharply keeps the older copies and leaves the baseline as it was, so
     * the next daily run compares against the last good one too; [acceptShrink] (the owner's
     * own "Back up now") takes the new size as normal instead. [onKeptOlder] hears of a shrink.
     */
    internal suspend fun run(
        acceptShrink: Boolean = false,
        onKeptOlder: (previous: SafeBackupBaseline, written: SafeBackupResult) -> Unit = { _, _ -> },
    ): String? = mutex.withLock {
        withContext(Dispatchers.IO) {
            val settings = settingsStore.settingsFlowRaw.first()
            // Unreadable settings: nothing to back up, and nothing can be recorded either.
            if (settings.init) return@withContext "Settings could not be read right now."
            var written: SafeBackupResult? = null
            val baseline = SafeBackupBaseline(settings.safeBackupLastChats, settings.safeBackupLastBytes)
                .takeIf { !acceptShrink && (it.chats > 0 || it.bytes > 0L) }
            val error = try {
                written = backUp(settings, baseline, settings.safeBackupLastGoodName.ifBlank { null })
                null
            } catch (e: Throwable) {
                if (e is CancellationException) {
                    // Stopped by the system: recorded even though this run is being cancelled. A
                    // failed write is only logged, so it can never replace the cancellation.
                    withContext(NonCancellable) {
                        runCatching { settingsStore.update { it.copy(safeBackupLastError = SAFE_BACKUP_STOPPED) } }
                            .onFailure { Log.w(TAG, "could not record the stopped safe backup", it) }
                    }
                    throw e
                }
                safeBackupFailureMessage(e) ?: throw e
            }
            if (error != null) Log.w(TAG, "safe backup failed: $error")
            val keptOlder = written?.keptOlder == true
            val now = System.currentTimeMillis()
            settingsStore.update {
                if (error == null) {
                    it.copy(
                        safeBackupLastSuccessAt = now,
                        safeBackupLastError = "",
                        // A shrunken backup does not become the new normal on its own.
                        safeBackupLastChats = if (keptOlder) it.safeBackupLastChats else written?.chats ?: it.safeBackupLastChats,
                        safeBackupLastBytes = if (keptOlder) it.safeBackupLastBytes else written?.bytes ?: it.safeBackupLastBytes,
                        safeBackupLastGoodName = if (keptOlder) it.safeBackupLastGoodName else written?.name ?: it.safeBackupLastGoodName,
                        // A backup that survives a reinstall is what the reminder asks for.
                        backupReminderConfig = it.backupReminderConfig.copy(lastBackupTime = now),
                    )
                } else {
                    it.copy(safeBackupLastError = error)
                }
            }
            if (keptOlder) written?.let { onKeptOlder(SafeBackupBaseline(settings.safeBackupLastChats, settings.safeBackupLastBytes), it) }
            error
        }
    }

    private suspend fun backUp(settings: Settings, baseline: SafeBackupBaseline?, lastGoodName: String?): SafeBackupResult {
        if (settings.safeBackupTreeUri.isBlank()) throw SafeBackupProblem("No backup folder chosen.")
        val uri = settings.safeBackupTreeUri.toUri()
        val granted = context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
        if (!granted) throw SafeBackupProblem("Lost access to the backup folder. Choose it again.")
        val passphrase = passphraseStore.read() ?: throw SafeBackupProblem(
            if (passphraseStore.isSet()) "The passphrase could not be opened. Set it again." else "No passphrase set.",
        )
        try {
            val folder = DocumentTreeFolder(context, uri)
            // Workspaces ride along up to a cap; a backup that would still be too big to
            // restore is made without them rather than not at all.
            val archive = try {
                backupManager.createBackup(
                    includeDatabase = true,
                    includeFiles = true,
                    includeCredentials = true,
                    includeWorkspace = true,
                    workspaceCapBytes = SAFE_BACKUP_WORKSPACE_CAP_BYTES,
                )
            } catch (e: BackupTooLargeException) {
                Log.w(TAG, "safe backup too big with workspaces (${e.reason}); retrying without them")
                backupManager.createBackup(
                    includeDatabase = true,
                    includeFiles = true,
                    includeCredentials = true,
                )
            }
            val result = writeSafeBackup(archive, passphrase, folder, settings.safeBackupKeep, LocalDateTime.now(), baseline, lastGoodName)
            Log.i(TAG, "safe backup written and checked: ${result.name}, ${result.chats} chats")
            return result
        } finally {
            passphrase.fill('\u0000')
        }
    }
}

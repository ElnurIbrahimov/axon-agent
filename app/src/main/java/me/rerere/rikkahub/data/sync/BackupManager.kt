package me.rerere.rikkahub.data.sync

import android.annotation.SuppressLint
import android.content.Context
import android.os.storage.StorageManager
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.datastore.CrewIdentityMigration
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.migration.SettingsJsonMigrator
import me.rerere.rikkahub.data.datastore.secure.AndroidKeystoreSecretKeyProvider
import me.rerere.rikkahub.data.datastore.secure.PrefsFileCipher
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.ImportedDatabaseReconciler
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.utils.AppRestart
import me.rerere.rikkahub.utils.SecretRedaction
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Security round - ceilings for reading an untrusted backup archive. Mirrors ArchiveTools'
 * unzip caps: 100k entries / 1 GiB per entry / 2 GiB total. stageRestore and BackupBrowser
 * consult [backupArchiveLimitViolation] so a crafted archive cannot exhaust disk before
 * any schema check runs.
 */
internal const val BACKUP_MAX_ENTRIES = 100_000
internal const val BACKUP_MAX_ENTRY_BYTES = 1L * 1024 * 1024 * 1024
internal const val BACKUP_MAX_TOTAL_BYTES = 2L * 1024 * 1024 * 1024

/**
 * Size ceilings for one archive. The fixed 1 GiB / 2 GiB pair made a backup stop working for
 * good once the chats database passed 1 GiB; when the phone has room, the ceilings follow the
 * free space instead (still bounded, so a crafted archive cannot fill the disk). [entryBytes] and
 * [totalBytes] bound the unpacked content (what a restore writes); [diskBytes] is the room for one
 * copy of what is written, and [freeBytes] the room for everything written at once.
 */
internal data class BackupSizeLimits(
    val entryBytes: Long,
    val totalBytes: Long,
    val diskBytes: Long = Long.MAX_VALUE,
    val freeBytes: Long = Long.MAX_VALUE,
) {
    companion object {
        val FIXED = BackupSizeLimits(BACKUP_MAX_ENTRY_BYTES, BACKUP_MAX_TOTAL_BYTES)
        /** Room a backup or a restore leaves free, so the app's own writes keep working. */
        internal const val FREE_SPACE_RESERVE_BYTES = 512L * 1024 * 1024

        /**
         * [usableBytes] free where the archive is written; [copies] of it that exist there at once.
         * The disk room never goes above what is free: on a nearly full phone a backup stops before
         * it fills the disk under the chats being saved.
         */
        fun forFreeSpace(usableBytes: Long, copies: Int = 1): BackupSizeLimits {
            val free = (usableBytes - FREE_SPACE_RESERVE_BYTES).coerceAtLeast(0)
            val room = free / copies.coerceAtLeast(1)
            val ceilings = if (room > BACKUP_MAX_TOTAL_BYTES) BackupSizeLimits(room, room) else FIXED
            return ceilings.copy(diskBytes = room, freeBytes = free)
        }
    }
}

/** Cap for JSON entries read with readBytes() (settings.json / the manifest). 32 MiB. */
internal const val BACKUP_MAX_JSON_BYTES = 32L * 1024 * 1024

/**
 * Returns a refusal message when the running totals cross a backup-archive ceiling, or
 * null when the read may continue. Pure so it is unit-testable without fixtures.
 */
internal fun backupArchiveLimitViolation(
    iteratedEntries: Int,
    entryBytes: Long,
    totalBytes: Long,
    limits: BackupSizeLimits = BackupSizeLimits.FIXED,
    /** What reaches the disk; a restore writes the unpacked bytes, an export about its compressed size. */
    writtenBytes: Long = totalBytes,
): String? = when {
    iteratedEntries > BACKUP_MAX_ENTRIES -> "Backup archive has too many entries"
    entryBytes > limits.entryBytes -> "Backup entry is too large"
    totalBytes > limits.totalBytes -> "Backup archive is too large"
    writtenBytes > limits.diskBytes -> NOT_ENOUGH_SPACE
    else -> null
}

/** The limit hit when the free space, not a fixed ceiling, stopped the archive. */
internal const val NOT_ENOUGH_SPACE = "Not enough free space"

/**
 * The most the next entry may unpack to after [unpackedSoFar] bytes, and what to say past it: the
 * entry ceiling, what is left of the total, and what is left of the free room, whichever is least.
 * Declared sizes can lie, so this bounds the bytes actually written.
 */
internal fun BackupSizeLimits.nextEntryCap(unpackedSoFar: Long): Pair<Long, String> {
    val ceiling = minOf(entryBytes, totalBytes - unpackedSoFar)
    val room = (diskBytes - unpackedSoFar).coerceAtLeast(0)
    return if (room < ceiling) room to NOT_ENOUGH_SPACE else ceiling to "Backup archive exceeds its size ceiling"
}

/** Room to write into [dir], counting cache the system can clear; usable space if that fails. */
@SuppressLint("UsableSpace") // the fallback only
internal fun allocatableBytesOf(context: Context, dir: File): Long = runCatching {
    val storage = context.getSystemService(StorageManager::class.java)
    storage.getAllocatableBytes(storage.getUuidForPath(dir))
}.getOrElse { dir.usableSpace }

/** The share of its size a database or JSON entry is counted at on the disk; deflate does far better on chat text. */
internal const val COMPRESSIBLE_SHARE = 0.6

/**
 * Running tally for an export. Restore refuses an archive past [backupArchiveLimitViolation]'s
 * ceilings, so export stops at the same point instead of writing a backup that can never be
 * restored, and says what to leave out.
 */
internal class BackupExportBudget(private val limits: BackupSizeLimits = BackupSizeLimits.FIXED) {
    private var entries = 0
    private var totalBytes = 0L
    private var writtenBytes = 0L
    private var occupiedBytes = 0L

    /**
     * An entry of [bytes] unpacked. A [compressible] one (the database, JSON) is counted on the
     * disk at [COMPRESSIBLE_SHARE] of its size, which deflate beats by far on chat text; media is
     * counted whole.
     */
    fun add(name: String, bytes: Long, compressible: Boolean = false) {
        entries++
        totalBytes += bytes
        writtenBytes += if (compressible) (bytes * COMPRESSIBLE_SHARE).toLong() else bytes
        refuse(name, backupArchiveLimitViolation(entries, bytes, totalBytes, limits, writtenBytes))
    }

    /** A file this export keeps on the same disk while the archive is written (the database copy). */
    fun occupy(name: String, bytes: Long) {
        occupiedBytes += bytes
        refuse(name, null)
    }

    private fun refuse(name: String, violation: String?) {
        val found = violation ?: NOT_ENOUGH_SPACE.takeIf { writtenBytes + occupiedBytes > limits.freeBytes }
        found?.let { reason ->
            throw BackupTooLargeException(
                reason,
                if (reason == NOT_ENOUGH_SPACE) {
                    "There is not enough free space for this backup (at $name). " +
                        "Free some space, or leave out files or workspaces, and try again."
                } else {
                    "This backup could not be restored ($reason, at $name). " +
                        "Leave out files or workspaces and export again."
                },
            )
        }
    }
}

/** An export stopped by [BackupExportBudget]; [reason] is the short limit that was hit. */
internal class BackupTooLargeException(val reason: String, message: String) : IllegalStateException(message)

private val LOCAL_FILE_URL = Regex("""file://[^"\s\\]+""")
private val TOOL_OUTPUT_POINTER = Regex("""/tool_outputs/([A-Za-z0-9._-]+)""")

/**
 * The local files a stored `message_node.messages` value refers to: absolute paths of `file://`
 * links, and `tool_outputs/<name>` for the "/tool_outputs/<name>" pointers left by long tool results.
 */
private fun localFilePaths(messagesJson: String): Sequence<String> =
    LOCAL_FILE_URL.findAll(messagesJson).mapNotNull { runCatching { java.net.URI(it.value).path }.getOrNull() } +
        TOOL_OUTPUT_POINTER.findAll(messagesJson).map { "${FileFolders.TOOL_OUTPUTS}/${it.groupValues[1]}" }

/**
 * Files that incognito conversations refer to and no other conversation does. The database copy
 * in a backup drops incognito chats (DatabaseBackup.stripEphemeral); their attachments and images
 * must stay out of the archive too. A file a normal chat also uses is kept.
 */
internal fun incognitoOnlyFiles(incognitoRows: Sequence<String>, otherRows: Sequence<String>): Set<String> =
    incognitoRows.flatMap(::localFilePaths).toSet() - otherRows.flatMap(::localFilePaths).toSet()

/** Link-safe recursive walk: File.walkTopDown descends
 *  through symlinked directories (a loop in user content spins forever); NIO's walk does
 *  not follow links by default. Mirrors the workspace walk's protection. */
private fun linkSafeFiles(root: File): Sequence<File> {
    if (!root.isDirectory) return emptySequence()
    val out = ArrayList<File>()
    Files.walkFileTree(
        root.toPath(),
        object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile) out += file.toFile()
                return FileVisitResult.CONTINUE
            }
        },
    )
    return out.asSequence()
}

/**
 * Copy [this] into [output] counting the bytes ACTUALLY produced, and
 * abort past [maxBytes]. ZipEntry.size is declared central-directory metadata a crafted
 * archive can lie about, so every cap on decompressed content must be enforced on the
 * stream, never the declared sizes.
 */
internal fun InputStream.copyToWithLimit(
    output: OutputStream,
    maxBytes: Long,
    limitMessage: () -> String,
): Long {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0L
    while (true) {
        val read = read(buffer)
        if (read < 0) break
        total += read
        if (total > maxBytes) throw IllegalArgumentException(limitMessage())
        output.write(buffer, 0, read)
    }
    return total
}

/**
 * A portable credential snapshot (Telegram token, video keys, SSH secrets, Settings › Keys) read
 * into memory under the same decompressed-size cap as every entry, and handed back sealed by
 * [seal], with the plaintext byte count for the archive total. The restore writes only the sealed
 * bytes, once: plaintext written first and overwritten later can outlive the overwrite on flash.
 */
internal fun sealPortableEntry(
    input: InputStream,
    maxBytes: Long,
    /** What to say past [maxBytes]: the ceiling, or no room left ([BackupSizeLimits.nextEntryCap]). */
    limitMessage: String = "Backup archive exceeds its size ceiling",
    seal: (ByteArray) -> ByteArray,
): Pair<ByteArray, Long> {
    val plain = ByteArrayOutputStream()
    val read = input.copyToWithLimit(plain, maxBytes) { limitMessage }
    return seal(plain.toByteArray()) to read
}

/**
 * Read a zip entry into memory with the cap enforced on the decompressed
 * stream. Returns null when the entry exceeds [maxBytes] (callers treat that as a
 * rejected entry). The declared size is deliberately not consulted.
 */
internal fun readZipEntryBounded(zip: ZipFile, entry: ZipEntry, maxBytes: Long): ByteArray? {
    val out = ByteArrayOutputStream()
    return try {
        zip.getInputStream(entry).use { input ->
            input.copyToWithLimit(out, maxBytes) { "Backup entry exceeds its read cap" }
        }
        out.toByteArray()
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** Scratch a running backup may still own is swept only past this age. */
internal const val STALE_SCRATCH_MS = 6L * 60 * 60 * 1000

/**
 * Single-use restore/browse temp archives in cacheDir survive a failed
 * restore or a process death (their deletes live on paths that may never run); sweep them
 * once per launch. Returns the number of entries removed.
 */
internal fun pruneStaleTempArchives(cacheDir: File, nowMs: Long = System.currentTimeMillis()): Int {
    val stale = cacheDir.listFiles()?.filter {
        it.name.startsWith("temp_restore_") || it.name.startsWith("temp_browse_") ||
            it.name.startsWith("temp_chatbox_") || it.name.startsWith("temp_cherry_") ||
            it.name.startsWith("backup-browse-") ||
            // The remote-restore and export temp archives also die on
            // process death before their finally blocks run.
            it.name.startsWith("restore-") || it.name.startsWith("backup_") ||
            // The passphrase-restore decrypt target ("decrypted_<ts>.zip")
            // could survive a process death in the picker's cache dir: a PLAINTEXT copy of
            // an archive the user explicitly encrypted.
            it.name.startsWith("decrypted_") ||
            // BackupCipher's half-written siblings: a .dec.tmp is plaintext.
            it.name.endsWith(".dec.tmp") || it.name.endsWith(".enc.tmp") ||
            // The safe-backup verify copy (secrets.json included) and the export staging
            // directory (a full database copy, incognito chats not yet removed). A running
            // backup may own them, so only old ones go.
            (
                (it.name.startsWith("safe-verify-") || it.name.startsWith("backup-")) &&
                    nowMs - it.lastModified() > STALE_SCRATCH_MS
                )
    } ?: return 0
    var removed = 0
    for (file in stale) {
        if (runCatching { file.deleteRecursively() }.getOrDefault(false)) removed++
    }
    return removed
}

/**
 * Security round - refuse to open a crafted database before the engine touches it:
 * PRAGMA integrity_check must report "ok" on the staged copy.
 */
internal fun backupDatabaseIntegrityOk(databaseFile: File): Boolean = runCatching {
    android.database.sqlite.SQLiteDatabase.openDatabase(
        databaseFile.absolutePath,
        null,
        android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
    ).use { db ->
        db.rawQuery("PRAGMA integrity_check", null).use { cursor ->
            cursor.moveToFirst() && cursor.getString(0).equals("ok", ignoreCase = true)
        }
    }
}.getOrDefault(false)

/**
 * A staged database whose committed data lives in its `-wal` sidecar was put
 * through [backupDatabaseIntegrityOk] WITHOUT that sidecar, so the probe judged the wrong
 * bytes (and a pass could hide a payload that only materializes after the WAL merges).
 * Checkpoint the staged pair before probing: best-effort - when it cannot run (busy,
 * malformed) the probe still proceeds and the restore entry narrates the same flow as
 * before. The source of a backup is not being written, so TRUNCATE is safe here.
 */
internal fun mergeStagedWalForProbe(databaseFile: File): Boolean {
    val wal = File(databaseFile.path + "-wal")
    if (!wal.isFile || wal.length() == 0L) return true
    return runCatching {
        android.database.sqlite.SQLiteDatabase.openDatabase(
            databaseFile.absolutePath,
            null,
            android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
        ).use { db ->
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            true
        }
    }.onFailure {
        android.util.Log.w("BackupManager", "staged WAL merge failed; probing as staged: ${it.message}", it)
    }.getOrDefault(false)
}

/**
 * Takes the safety copy with the database still open to writes (with files it can take minutes,
 * and a write held that long would be lost at the restart), then closes [gate] and publishes the
 * staged restore. What lands between the copy and the publish stays in the database the restore
 * replaces, which the Backup page lists to merge back. From the publish on, the gate holds every
 * write until the process restarts; a publish that fails opens it again.
 */
internal suspend fun publishBehindWriteGate(
    gate: WriteGate,
    keepCopy: suspend () -> String?,
    allowWithoutSafetyCopy: Boolean,
    publish: () -> Unit,
) {
    val safetyCopyFailure = keepCopy()
    requireSafetyCopy(safetyCopyFailure, allowWithoutSafetyCopy)
    currentCoroutineContext().ensureActive()
    gate.close()
    try {
        publish()
    } catch (e: Throwable) {
        gate.open()
        throw e
    }
}

/** Shared archive format and restore lifecycle for local, WebDAV and S3 backups. */
class BackupManager(
    private val context: Context,
    private val database: AppDatabase,
    private val settingsStore: SettingsStore,
    private val json: Json,
    // Portable credential snapshots read these two stores on export and
    // re-apply them through their own write paths after a restore (see PortableCredentials).
    private val telegramPreferences: me.rerere.rikkahub.data.telegram.TelegramBotPreferences,
    private val videoGenPreferences: me.rerere.rikkahub.videogen.VideoGenPreferences,
    // Settings › Keys: carried opened only by a credentials backup, re-sealed on the next launch.
    private val httpKeyStore: me.rerere.rikkahub.data.datastore.secure.HttpKeyStore? = null,
    // Settings › Email: the same, for the one IMAP account and its app password.
    private val emailAccountStore: me.rerere.rikkahub.data.email.EmailAccountStore? = null,
    // Skill secrets (keys typed on a skill's page): the same, re-sealed per skill on the next launch.
    private val skillSecretsStore: me.rerere.rikkahub.skills.js.SkillSecretsStore? = null,
    /** Room to write into a folder; the phone's own count unless a test passes one. */
    private val freeSpace: ((File) -> Long)? = null,
) {
    private val restoreMutex = Mutex()

    /** Holds the live database's writer once a restore is staged (see [publishBehindWriteGate]). */
    private val writeGate = DatabaseWriteGate(
        begin = { database.openHelper.writableDatabase.beginTransaction() },
        end = { database.openHelper.writableDatabase.endTransaction() },
    )

    suspend fun createBackup(
        includeDatabase: Boolean,
        includeFiles: Boolean,
        includeCredentials: Boolean = false,
        includeWorkspace: Boolean = false,
        /** Local-only archives (the pre-restore snapshot) keep incognito chats and their files. */
        keepIncognito: Boolean = false,
        /** Past this many bytes, workspace files are left out (named in the manifest). */
        workspaceCapBytes: Long? = null,
        /** The files/ folders [includeFiles] carries; the smaller off-phone copy takes only some. */
        fileFolders: List<String> = ARCHIVED_FILE_FOLDERS,
        /**
         * Leaves the rebuildable search caches out of the database copy (keyword index, meaning-search
         * vectors): only for the copy that leaves the phone, where every megabyte counts.
         */
        dropDerivedCaches: Boolean = false,
    ): File = withContext(Dispatchers.IO) {
        require(ARCHIVED_FILE_FOLDERS.containsAll(fileFolders)) { "not a backed-up folder: ${fileFolders - ARCHIVED_FILE_FOLDERS.toSet()}" }
        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
        val archive = File.createTempFile("backup_${timestamp}_", ".zip", context.cacheDir)
        val staging = Files.createTempDirectory(context.cacheDir.toPath(), "backup-").toFile()
        try {
            val settings = settingsStore.settingsFlowRaw.first()
            // The placeholder served while the settings store is unreadable is not the
            // owner's settings: an archive of it would pass for a good backup and push real
            // ones out of retention.
            check(!settings.init) { "Settings could not be read right now, so no backup was written. Try again in a minute." }
            // The archive and its encrypted copy sit in the cache at once.
            val budget = BackupExportBudget(BackupSizeLimits.forFreeSpace(allocatableBytes(context.cacheDir), copies = 2))
            val skippedFiles = mutableListOf<String>()
            var conversationRefs = emptyList<BackupConversationRef>()
            ZipOutputStream(FileOutputStream(archive)).use { zip ->
                fun putEntry(name: String, bytes: ByteArray) {
                    budget.add(name, bytes.size.toLong(), compressible = true)
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
                // The default payload is safe to share: credential-shaped fields are
                // masked here. The full document is written ONLY to secrets.json, and
                // only when the caller explicitly included credentials.
                putEntry(
                    "settings.json",
                    redactSettingsJsonForBackup(json, json.encodeToString(settings)).toByteArray(Charsets.UTF_8),
                )
                if (includeCredentials) {
                    putEntry("secrets.json", json.encodeToString(settings).toByteArray(Charsets.UTF_8))
                    // The raw telegram_bot / video_gen store files cannot be
                    // decrypted off-device (device-bound keystore key). With credentials the
                    // export also carries plaintext-JSON snapshots (same trust level as
                    // secrets.json) that the next launch re-applies through the stores so
                    // the local key re-wraps them.
                    putEntry(
                        PortableCredentials.TELEGRAM_ENTRY,
                        json.encodeToString(
                            PortableCredentials.TelegramSnapshot.serializer(),
                            PortableCredentials.telegramSnapshot(telegramPreferences.current()),
                        ).toByteArray(Charsets.UTF_8),
                    )
                    putEntry(
                        PortableCredentials.SSH_ENTRY,
                        json.encodeToString(
                            PortableCredentials.SshSecretsSnapshot.serializer(),
                            PortableCredentials.sshSnapshot(database.sshHostDao().getAll()),
                        ).toByteArray(Charsets.UTF_8),
                    )
                    putEntry(
                        PortableCredentials.VIDEO_ENTRY,
                        json.encodeToString(
                            PortableCredentials.VideoGenSnapshot.serializer(),
                            PortableCredentials.videoGenSnapshot(videoGenPreferences.current())
                                .copy(media = videoGenPreferences.mediaEntries()),
                        ).toByteArray(Charsets.UTF_8),
                    )
                    httpKeyStore?.let { keys ->
                        putEntry(
                            PortableCredentials.HTTP_KEYS_ENTRY,
                            json.encodeToString(
                                PortableCredentials.HttpKeysSnapshot.serializer(),
                                PortableCredentials.httpKeysSnapshot(keys),
                            ).toByteArray(Charsets.UTF_8),
                        )
                    }
                    emailAccountStore?.let(PortableCredentials::emailSnapshot)?.let { account ->
                        putEntry(
                            PortableCredentials.EMAIL_ENTRY,
                            json.encodeToString(PortableCredentials.EmailAccountSecret.serializer(), account).toByteArray(Charsets.UTF_8),
                        )
                    }
                    skillSecretsStore?.let(PortableCredentials::skillSecretsSnapshot)
                        ?.takeIf { it.secrets.isNotEmpty() }
                        ?.let { secrets ->
                            putEntry(
                                PortableCredentials.SKILL_SECRETS_ENTRY,
                                json.encodeToString(PortableCredentials.SkillSecretsSnapshot.serializer(), secrets).toByteArray(Charsets.UTF_8),
                            )
                        }
                }
                // Config stores ride every export; the credential-gated stores only with
                // the credentials toggle, matching the secrets.json rule.
                val storeNames = BACKED_UP_STORE_FILES +
                    if (includeCredentials) CREDENTIAL_STORE_FILES else emptyList()
                for (store in storeNames) {
                    val storeFile = File(context.filesDir, "datastore/$store.preferences_pb")
                    if (storeFile.isFile) {
                        addFile(zip, budget, storeFile, preferenceStoreZipName(store))
                    }
                }
                if (includeDatabase) {
                    val snapshot = File(staging, SQLiteConfiguration.DATABASE_NAME)
                    DatabaseBackup.createSnapshot(database.openHelper.writableDatabase, snapshot)
                    // No archive carries pinned approvals, not even the local pre-restore copy.
                    DatabaseBackup.stripPins(context, snapshot)
                    // The private day logs (usage, places) never leave the phone: a local-only
                    // copy keeps them, an encrypted keys-included one keeps the places he named.
                    if (!keepIncognito) DatabaseBackup.stripPrivateLogs(context, snapshot, keepNamedPlaces = includeCredentials)
                    // Incognito conversations never ride into an archive.
                    // Fail closed: the previous runCatching logged a
                    // strip failure and archived the snapshot anyway, so schema drift (and the
                    // nonexistent `message_embeddings` DELETE) silently shipped incognito
                    // content. No archive is better than a leaking archive.
                    if (!keepIncognito) DatabaseBackup.stripEphemeral(context, snapshot)
                    // A restore rebuilds the keyword index and re-embeds recent messages on its own.
                    if (dropDerivedCaches) DatabaseBackup.stripDerivedCaches(context, snapshot)
                    // Both scrubs zero what they delete; the VACUUM drops the freed pages too, so
                    // no deleted text rides the archive as bytes.
                    if (!keepIncognito) DatabaseBackup.vacuumSnapshot(context, snapshot)
                    // Best effort: the archive is being written either way; a failed read only
                    // costs the backup browser its fast path.
                    conversationRefs = runCatching { DatabaseBackup.conversationRefs(context, snapshot) }
                        .onFailure { Log.w("BackupManager", "Manifest conversation index failed", it) }
                        .getOrDefault(emptyList())
                    // The copy stays in the cache while the zip is written beside it.
                    budget.occupy(DatabaseBackup.ARCHIVE_DATABASE, snapshot.length())
                    addFile(zip, budget, snapshot, DatabaseBackup.ARCHIVE_DATABASE, compressible = true)
                }
                if (includeFiles) {
                    val incognitoFiles = if (keepIncognito) emptySet() else incognitoFilePaths()
                    for (folder in fileFolders) {
                        val directory = File(context.filesDir, folder)
                        // SKILLS uses a link-safe walk: the old
                        // walkTopDown() descended through symlinked directories, so a loop
                        // in user content could spin the backup forever (the workspace walk
                        // below already used NIO, which never follows links).
                        val files = if (folder in NESTED_ARCHIVED_FOLDERS) linkSafeFiles(directory)
                        else directory.listFiles().orEmpty().asSequence()
                        for (file in files.filter { it.isFile && it.absolutePath !in incognitoFiles }) {
                            currentCoroutineContext().ensureActive()
                            val relative = file.relativeTo(directory).invariantSeparatorsPath
                            if ("$folder/$relative" in incognitoFiles) continue
                            PendingRestore.resolveInside(directory, relative)
                            addFile(zip, budget, file, "$folder/$relative")
                        }
                    }
                }
                if (includeWorkspace) {
                    // Wire-up round - workspace user files only (`files/` under each
                    // workspace). The rootfs (`linux/`) and `tmp/` are never archived.
                    val ctx = currentCoroutineContext()
                    val workspaceArea = File(context.filesDir, FileFolders.WORKSPACES)
                    // Past [workspaceCapBytes], workspace files are left out and named in the
                    // manifest instead of making the whole backup too big to write.
                    var workspaceBytes = 0L
                    for (workspace in workspaceArea.listFiles().orEmpty()) {
                        if (!workspace.isDirectory) continue
                        val userFiles = File(workspace, BACKUP_WORKSPACE_FILES_AREA)
                        if (!userFiles.isDirectory) continue
                        // NIO walk: link-following is off by default, so a symlink loop in
                        // user content cannot spin the backup forever.
                        Files.walkFileTree(
                            userFiles.toPath(),
                            object : SimpleFileVisitor<Path>() {
                                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                                    if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                                    ctx.ensureActive()
                                    val relative = userFiles.toPath().relativize(file)
                                        .toString().replace(File.separatorChar, '/')
                                    val (archivable, refused) = splitArchivableWorkspaceFiles(workspace.name, listOf(relative))
                                    if (archivable.isEmpty()) {
                                        skippedFiles += refused
                                        return FileVisitResult.CONTINUE
                                    }
                                    if (workspaceCapBytes != null && workspaceBytes + attrs.size() > workspaceCapBytes) {
                                        skippedFiles += "${workspace.name}/$relative"
                                        return FileVisitResult.CONTINUE
                                    }
                                    workspaceBytes += attrs.size()
                                    PendingRestore.resolveInside(userFiles, relative)
                                    addFile(zip, budget, file.toFile(), workspaceEntryZipName(workspace.name, relative))
                                    return FileVisitResult.CONTINUE
                                }
                            },
                        )
                    }
                }
                putEntry(
                    BACKUP_MANIFEST_ENTRY,
                    json.encodeToString(
                        buildManifest(
                            settings = settings,
                            includeDatabase = includeDatabase,
                            includeFiles = includeFiles,
                            includeCredentials = includeCredentials,
                            includeWorkspace = includeWorkspace,
                            conversations = conversationRefs,
                        ).copy(skippedFiles = skippedFiles.toList())
                    ).toByteArray(Charsets.UTF_8),
                )
                if (skippedFiles.isNotEmpty()) {
                    Log.w("BackupManager", "backup left out ${skippedFiles.size} file(s) restore would refuse: $skippedFiles")
                }
            }
            archive
        } catch (e: Throwable) {
            archive.delete()
            throw e
        } finally {
            staging.deleteRecursively()
        }
    }

    /**
     * Applies portable credential snapshots a restore installed under
     * files/portable-datastore, then deletes them. Runs once per launch from AxonApp
     * after Koin/Room are up; a failure keeps the files so the next launch retries.
     */
    suspend fun applyPortableCredentials(): Int = withContext(Dispatchers.IO) {
        PortableCredentials.applyPending(
            context, telegramPreferences, videoGenPreferences, json, database.sshHostDao(), httpKeyStore, emailAccountStore,
            skillSecretsStore,
        )
    }

    suspend fun stageRestore(
        archive: File,
        includeDatabase: Boolean,
        includeFiles: Boolean,
        includeWorkspace: Boolean = false,
        /**
         * False for an archive pulled from WebDAV/S3. Such archives are not authenticated (and
         * may travel over http), and a real cloud backup never holds credentials (the upload
         * refuses them unencrypted), so its secrets.json, credential snapshots and credential
         * stores are dropped: a planted archive could otherwise install a stranger's Telegram
         * bot token and whitelist, or approval grants, i.e. remote control of the agent.
         */
        trustCredentials: Boolean = true,
        /** True only after he confirmed restoring with no copy of the current data. */
        allowWithoutSafetyCopy: Boolean = false,
        /**
         * The `.keys` folder beside a pre-restore copy being restored (an undo): its sealed
         * stores replace the archive's redacted settings, so the keys come back too.
         */
        sealedStores: File? = null,
    ): RestoreContents =
        withContext(Dispatchers.IO) {
            restoreMutex.withLock {
                val restore = pendingRestore(context)
                val staging = restore.createStagingDirectory()
                try {
                    val payload = File(staging, "payload")
                    val stagedDatabase = File(payload, "database/${SQLiteConfiguration.DATABASE_NAME}")
                    val stagedWal = File(stagedDatabase.path + "-wal")
                    val seen = mutableSetOf<String>()
                    var restoredEntries = 0
                    var iteratedEntries = 0
                    var totalBytes = 0L
                    var restoredSettings = false
                    var restoredCredentials = false
                    var restoredFiles = 0
                    var restoredWorkspace = 0
                    // The manifest is read inside the ZipFile block
                    // but the staged database is judged after it closes; keep it reachable so
                    // a newer-schema error can name the archive's app version.
                    var archiveManifest: BackupManifest? = null
                    var archiveHasManifest = false
                    ZipFile(archive).use { zip ->
                        // Read the manifest FIRST: it decides whether the
                        // archive's database is staged regardless of the sync/import
                        // checkboxes (a bandwidth knob that used to silently skip the DB).
                        val (hasManifest, manifest) = readArchiveManifest(zip, json)
                        archiveManifest = manifest
                        archiveHasManifest = hasManifest
                        val extractDatabase = effectiveIncludeDatabase(manifest?.includesDatabase, includeDatabase)
                        if (extractDatabase && !includeDatabase) {
                            Log.i(
                                "BackupManager",
                                "staging the archive database: the manifest includes it, the selection excluded it",
                            )
                        }
                        // Mirror the DB authority for FILES and
                        // WORKSPACE: an archive holding them used to restore with those
                        // categories silently skipped when the current config had the
                        // toggles off (asymmetric with the DB rule right above).
                        val extractFiles = effectiveIncludeDatabase(manifest?.includesFiles, includeFiles)
                        if (extractFiles && !includeFiles) {
                            Log.i(
                                "BackupManager",
                                "staging the archive files: the manifest includes them, the selection excluded them",
                            )
                        }
                        val extractWorkspace = effectiveIncludeDatabase(manifest?.includesWorkspace, includeWorkspace)
                        if (extractWorkspace && !includeWorkspace) {
                            Log.i(
                                "BackupManager",
                                "staging the archive workspace: the manifest includes it, the selection excluded it",
                            )
                        }
                        // Where each entry unpacks to; null = not restored (its category is off, SHM,
                        // or a directory). One answer for the room checks and the unpack below.
                        fun targetFor(entry: ZipEntry): File? = if (entry.isDirectory) null else when (entry.name) {
                                "settings.json" -> File(staging, "settings.json")
                                "secrets.json" -> File(staging, "secrets.json")
                                DatabaseBackup.ARCHIVE_DATABASE -> if (extractDatabase) stagedDatabase else null
                                DatabaseBackup.WAL -> if (extractDatabase) stagedWal else null
                                DatabaseBackup.SHM -> null // Rebuilt by SQLite; never restore shared-memory state.
                                else -> when {
                                    // Store files restore unconditionally: their presence in
                                    // the archive IS the exporter's opt-in, and they are
                                    // allowlisted by name against crafted entries.
                                    // Portable credential snapshots ride
                                    // the credentials toggle alongside secrets.json and are
                                    // installed under files/ for the next-launch apply.
                                    isPortableCredentialEntry(entry.name) ->
                                        PendingRestore.resolveInside(File(payload, "files"), entry.name)

                                    isRestorablePreferenceStore(entry.name) ->
                                        PendingRestore.resolveInside(File(payload, "files"), entry.name)

                                    extractFiles && isAttachment(entry.name) ->
                                        PendingRestore.resolveInside(File(payload, "files"), entry.name)

                                    extractWorkspace && isWorkspaceEntry(entry.name) ->
                                        PendingRestore.resolveInside(File(payload, "files"), entry.name)

                                    else -> null
                                }
                            }
                        fun restores(entry: ZipEntry): Boolean =
                            (trustCredentials || !untrustedArchiveDrops(entry.name)) && targetFor(entry) != null
                        // The declared sizes of what is unpacked are an upper bound for it. An entry
                        // that is skipped (attachments with files off, an untrusted credential) costs
                        // nothing, and used to refuse a restore the phone had room for.
                        val unpackedSize = zip.entries().asSequence().filter(::restores).sumOf { it.size.coerceAtLeast(0L) }
                        val freeBytes = allocatableBytes(staging)
                        restoreSpaceShortfall(unpackedSize, freeBytes)?.let { error(it) }
                        val limits = BackupSizeLimits.forFreeSpace(freeBytes)
                        for (entry in zip.entries()) {
                            currentCoroutineContext().ensureActive()
                            iteratedEntries++
                            val restored = restores(entry)
                            // entry.size is declared metadata and
                            // can lie; this pre-check is only a cheap early abort. The
                            // authoritative caps run on actually-decompressed bytes in
                            // copyToWithLimit below. An entry that is not unpacked is not counted.
                            val declared = if (restored) entry.size.coerceAtLeast(0) else 0L
                            backupArchiveLimitViolation(
                                iteratedEntries, declared, totalBytes, limits,
                                writtenBytes = totalBytes + declared,
                            )?.let { message ->
                                throw IllegalArgumentException(message)
                            }
                            if (entry.isDirectory) continue
                            if (!trustCredentials && untrustedArchiveDrops(entry.name)) {
                                android.util.Log.w("BackupManager", "stageRestore: skipped ${entry.name} from an untrusted archive")
                                continue
                            }
                            val target = targetFor(entry) ?: continue
                            require(seen.add(entry.name)) { "Duplicate backup entry: ${entry.name}" }
                            check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs()) {
                                "Cannot create backup staging directory"
                            }
                            // Count the bytes ACTUALLY decompressed (declared entry sizes can
                            // lie); the remaining total and the remaining free room bound them too.
                            val (entryCap, overCap) = limits.nextEntryCap(totalBytes)
                            zip.getInputStream(entry).use { input ->
                                if (isPortableCredentialEntry(entry.name)) {
                                    // Seal credential snapshots in memory before they are
                                    // installed under files/: the staging directory (and the
                                    // installed payload, until the next launch applies it) must
                                    // never hold the Telegram token, video API keys, SSH secrets
                                    // or saved keys in plaintext, not even briefly. PortableCredentials
                                    // unwraps through the stores' write paths and deletes the
                                    // file; a legacy plaintext snapshot still applies.
                                    val (sealed, read) = sealPortableEntry(input, entryCap, limitMessage = overCap) { plain ->
                                        PrefsFileCipher.wrap(plain, AndroidKeystoreSecretKeyProvider)
                                    }
                                    totalBytes += read
                                    FileOutputStream(target).use { output ->
                                        output.write(sealed)
                                        output.fd.sync()
                                    }
                                } else {
                                    FileOutputStream(target).use { output ->
                                        totalBytes += input.copyToWithLimit(output = output, maxBytes = entryCap) { overCap }
                                        output.fd.sync()
                                    }
                                }
                            }
                            restoredEntries++
                            // Classify what was staged so the restore entry
                            // points can report it (a bare "success" lied about skips).
                            when {
                                entry.name == "settings.json" -> restoredSettings = true
                                entry.name == "secrets.json" -> restoredCredentials = true
                                // Portable credential snapshots were counted as
                                // plain files, so a credentials-included archive under-reported
                                // ("files (7)" instead of "credentials", no data effect).
                                isPortableCredentialEntry(entry.name) -> restoredCredentials = true
                                entry.name == DatabaseBackup.ARCHIVE_DATABASE ||
                                    entry.name == DatabaseBackup.WAL -> Unit
                                isWorkspaceEntry(entry.name) -> restoredWorkspace++
                                else -> restoredFiles++
                            }
                        }
                    }
                    require(restoredEntries > 0) { "No selected data found in the backup" }
                    require(!stagedWal.exists() || stagedDatabase.exists()) { "Backup WAL has no matching database" }
                    if (stagedDatabase.exists()) {
                        // Merge a staged WAL into the database first, so the
                        // probe below judges the bytes the app will actually open.
                        mergeStagedWalForProbe(stagedDatabase)
                        // Security round - integrity first: a crafted database must fail here,
                        // before normalize/reconcile/Room ever open it.
                        require(backupDatabaseIntegrityOk(stagedDatabase)) {
                            "The backup database failed its integrity check"
                        }
                        DatabaseBackup.normalize(context, stagedDatabase)
                        // A backup exported from upstream RikkaHub lacks the fork-only tables and
                        // carries upstream's schema version; reconcile the staged copy before Room
                        // opens it so the import neither fails validation nor crashes on first launch.
                        ImportedDatabaseReconciler.reconcileDatabaseFile(stagedDatabase)
                        // Judge the staged schema version BEFORE
                        // Room opens the file: a backup from a newer app build gets the
                        // explicit NewerBackupSchemaException message (with the archive's
                        // appVersion) instead of Room's raw downgrade exception.
                        val backupSchemaVersion = DatabaseBackup.readSqliteUserVersion(stagedDatabase)
                        if (backupSchemaVersion != null &&
                            backupSchemaVersion > me.rerere.rikkahub.data.db.DATABASE_SCHEMA_VERSION
                        ) {
                            throw NewerBackupSchemaException(backupSchemaVersion, archiveManifest?.appVersion)
                        }
                        // Reject unsupported schemas before publishing; run supported old migrations on the copy.
                        val room = AppDatabaseFactory.create(context, stagedDatabase.absolutePath)
                        try {
                            // An archive made before pins were stripped, or a planted one: a
                            // restored database starts with no pinned approvals.
                            DatabaseBackup.scrubPins(room.openHelper.writableDatabase)
                            DatabaseBackup.checkpoint(room.openHelper.writableDatabase)
                        } finally {
                            room.close()
                        }
                        DatabaseBackup.removeSidecars(stagedDatabase)
                    }

                    val settingsFile = File(staging, "settings.json")
                    // Settings that cannot be restored are reported; the chats and files still are.
                    var settingsProblem: String? = null
                    if (settingsFile.isFile || File(staging, "secrets.json").isFile) {
                        val live = runCatching { settingsStore.settingsFlowRaw.first() }.onFailure {
                            Log.w("BackupManager", "Live-settings read for the restore merge failed", it)
                        }.getOrNull()
                        settingsProblem = stagePendingSettings(staging, json, archiveHasManifest, live) { plain ->
                            PrefsFileCipher.wrap(plain, AndroidKeystoreSecretKeyProvider)
                        }
                        if (settingsProblem != null) {
                            Log.w("BackupManager", "the archive's settings stay out of this restore: $settingsProblem")
                            restoredSettings = false
                        }
                    }
                    if (sealedStores != null) {
                        // An undo: the stores as they were, keys included, win over the archive's
                        // masked settings.json (which would otherwise be applied on top of them).
                        // Only a store that reads back now is installed; a cut-off copy or a lost
                        // key would boot the app on default settings.
                        val staged = AutoSnapshotRunner.stageableSealedStores(sealedStores) { name, bytes ->
                            AutoSnapshotRunner.sealedStoreOpens(name, bytes)
                        }
                        val skipped = AutoSnapshotRunner.SEALED_STORE_NAMES
                            .filter { File(sealedStores, "$it.preferences_pb").exists() } -
                            staged.map { it.name.removeSuffix(".preferences_pb") }.toSet()
                        if (skipped.isNotEmpty()) {
                            Log.w("BackupManager", "undo: sealed stores that do not read back stay out: $skipped")
                        }
                        for (sealed in staged) {
                            val target = PendingRestore.resolveInside(File(payload, "files"), "datastore/${sealed.name}")
                            check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs()) {
                                "Cannot create backup staging directory"
                            }
                            sealed.inputStream().use { input ->
                                FileOutputStream(target).use { output ->
                                    input.copyTo(output)
                                    output.fd.sync()
                                }
                            }
                        }
                        // Without a settings store that reads back, the archive's settings.json stays.
                        if (staged.any { it.name == "settings.preferences_pb" }) {
                            settingsFile.delete()
                            restoredSettings = true
                            settingsProblem = null
                        }
                        if (staged.isNotEmpty()) restoredCredentials = true
                    }
                    // From the publish on, the database this restore replaces takes no more writes
                    // until the app restarts to install it: a Telegram turn or a cron run would
                    // otherwise land in a file the restore sets aside.
                    publishBehindWriteGate(
                        gate = writeGate,
                        keepCopy = { keepPreRestoreSnapshot(includeFiles = restoredFiles > 0, includeWorkspace = restoredWorkspace > 0) },
                        allowWithoutSafetyCopy = allowWithoutSafetyCopy,
                    ) { restore.publish(staging) }
                    // The restore screen restarts sooner; this restarts the app even when that screen is gone.
                    AppRestart.after(context, RESTART_FALLBACK_MS)
                    RestoreContents(
                        database = stagedDatabase.exists(),
                        settings = restoredSettings,
                        credentials = restoredCredentials,
                        files = restoredFiles,
                        workspace = restoredWorkspace,
                        settingsProblem = settingsProblem,
                    )
                } finally {
                    staging.deleteRecursively()
                }
            }
        }

    /**
     * Keeps the data a restore is about to replace as a `pre_restore_` snapshot beside the auto
     * snapshots, so the snapshot list can bring it back: chats (incognito ones too, it never
     * leaves the device), settings, and the files when [includeFiles] (the restore replaces
     * them). Credentials stay out. Files that do not fit fall back to a snapshot without them,
     * which still counts as kept. Returns null when a copy was kept, else why none could be:
     * the caller stops the restore unless he confirmed going on without one.
     */
    private suspend fun keepPreRestoreSnapshot(includeFiles: Boolean, includeWorkspace: Boolean = false): String? {
        var archive: File? = null
        return try {
            // A restore that brings workspace files replaces the current ones, so they ride in
            // the copy too; when everything does not fit, chats and settings still do.
            archive = try {
                createBackup(
                    includeDatabase = true,
                    includeFiles = includeFiles,
                    includeWorkspace = includeWorkspace,
                    keepIncognito = true,
                )
            } catch (e: BackupTooLargeException) {
                if (!includeFiles && !includeWorkspace) throw e
                Log.w("BackupManager", "pre-restore snapshot: files do not fit (${e.reason}); keeping chats and settings only")
                createBackup(includeDatabase = true, includeFiles = false, keepIncognito = true)
            }
            val kept = AutoSnapshotRunner.storePreRestoreSnapshot(
                archive = archive,
                directory = AutoSnapshotRunner.snapshotDirectory(context.noBackupFilesDir),
                now = LocalDateTime.now(),
            )
            // The zip has the keys masked; the sealed stores beside it let an undo bring them back.
            val sealed = AutoSnapshotRunner.keepSealedStores(kept, File(context.filesDir, "datastore"))
            Log.i("BackupManager", "kept the data this restore replaces as ${kept.name} (+$sealed sealed stores)")
            null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("BackupManager", "PRE-RESTORE SNAPSHOT FAILED: no copy of the current data", e)
            e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        } finally {
            archive?.takeIf { it.exists() }?.delete()
        }
    }

    private fun buildManifest(
        settings: Settings,
        includeDatabase: Boolean,
        includeFiles: Boolean,
        includeCredentials: Boolean,
        includeWorkspace: Boolean,
        conversations: List<BackupConversationRef>,
    ): BackupManifest {
        return BackupManifest(
            createdAtEpochMs = System.currentTimeMillis(),
            appVersion = me.rerere.rikkahub.BuildConfig.VERSION_NAME,
            includesDatabase = includeDatabase,
            includesFiles = includeFiles,
            includesWorkspace = includeWorkspace,
            includesCredentials = includeCredentials,
            conversationCount = conversations.size,
            assistantCount = settings.assistants.size,
            conversations = conversations,
        )
    }

    /** Attachments and images of incognito chats, which never go into an archive. */
    private fun incognitoFilePaths(): Set<String> {
        val db = database.openHelper.readableDatabase
        fun rows(ephemeral: Int): Sequence<String> = sequence {
            db.query(
                "SELECT messages FROM message_node WHERE conversation_id IN " +
                    "(SELECT id FROM conversationentity WHERE is_ephemeral = $ephemeral)",
            ).use { cursor ->
                while (cursor.moveToNext()) cursor.getString(0)?.let { yield(it) }
            }
        }
        return incognitoOnlyFiles(rows(1), rows(0))
    }

    private fun addFile(zip: ZipOutputStream, budget: BackupExportBudget, file: File, name: String, compressible: Boolean = false) {
        budget.add(name, file.length(), compressible)
        zip.putNextEntry(ZipEntry(name))
        file.inputStream().use { it.copyTo(zip) }
        zip.closeEntry()
    }


    /** Room to unpack into [dir], counting cache the system can clear; usable space if that fails. */
    internal fun allocatableBytes(dir: File): Long = freeSpace?.invoke(dir) ?: allocatableBytesOf(context, dir)
    companion object {
        private fun pendingRestore(context: Context) = PendingRestore(
            root = restoreRoot(context),
            databaseFile = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME),
            filesDir = context.filesDir,
            // Staged sealed, like the credential snapshots; a plain one from an older build passes through.
            openSettings = { String(PrefsFileCipher.unwrap(it, AndroidKeystoreSecretKeyProvider), Charsets.UTF_8) },
        )

        private fun restoreRoot(context: Context) = File(context.noBackupFilesDir, "backup-restore")

        /** The databases completed restores replaced, kept a week, newest first. */
        internal fun replacedCopies(context: Context): List<ReplacedCopy> = PendingRestore.replacedCopies(restoreRoot(context))

        /** How long after staging the app restarts by itself when the restore screen did not. */
        private const val RESTART_FALLBACK_MS = 15_000L

        /** File marker consumed by the post-start sweep that rebuilds message_fts. */
        internal const val FTS_REBUILD_MARKER = "fts-rebuild-pending"

        /** Must finish before Koin, Room, SettingsStore or any background consumers are initialized. */
        suspend fun applyPendingRestore(context: Context, json: Json): Boolean = withContext(Dispatchers.IO) {
            val restore = pendingRestore(context)
            // A restore staged over a day ago that never began installing (its pin wipe marker
            // could not be written at every launch since) is dropped, and he is told.
            if (restore.dropIfStale()) throw RestoreDroppedException()
            // A restore that swaps the database leaves message_fts indexing the OLD corpus
            // (both files were replaced wholesale). Room is not open yet - this runs before
            // Koin - so leave a marker that the bounded post-start sweep consumes.
            val restoresDatabase = restore.hasPendingDatabase()
            // Any restore (settings alone can change what a job's assistant does) voids every
            // pinned approval. The marker is written durably BEFORE anything is installed, so a
            // restore that dies midway still wipes them on the next pin read; no marker, no
            // restore (it stays staged for the next launch). A marker left by a restore that did
            // not finish only errs toward wiping.
            if (restore.hasPending()) {
                try {
                    PendingRestore.writeDurably(File(context.noBackupFilesDir, me.rerere.rikkahub.data.pins.PINS_WIPE_MARKER), "1")
                } catch (e: java.io.IOException) {
                    Log.w("BackupManager", "Could not write the pin wipe marker; restore refused", e)
                    throw RestoreNotAppliedException(e)
                }
            }
            val applied = restore.apply { settingsJson ->
                SettingsStore.restoreBeforeInitialization(context, json.decodeFromString<Settings>(settingsJson))
            }
            if (applied && restoresDatabase) {
                runCatching {
                    File(context.noBackupFilesDir, FTS_REBUILD_MARKER).writeText("1")
                }.onFailure {
                    Log.w("BackupManager", "Could not write the post-restore index rebuild marker", it)
                }
                // The restored jobs and time triggers are armed once the app is up.
                runCatching {
                    File(context.noBackupFilesDir, me.rerere.rikkahub.service.CRON_REARM_MARKER).writeText("1")
                }.onFailure {
                    Log.w("BackupManager", "Could not write the post-restore re-arm marker", it)
                }
            }
            applied
        }
    }
}

/**
 * Redacts credential-shaped values from a serialized settings document for the DEFAULT
 * backup payload. Masking (instead of nulling) keeps the schema decodable, so a
 * credential-less restore still loads its non-secret fields. The unredacted document
 * is only ever written to secrets.json when credentials were explicitly included.
 */
internal fun redactSettingsJsonForBackup(json: Json, settingsJson: String): String =
    json.encodeToString(
        JsonElement.serializer(),
        SecretRedaction.redactSettings(json.parseToJsonElement(settingsJson)),
    )

/**
 * [restored] plus every live provider whose id the archive does not have: a provider added
 * after the backup was made, and its key, must survive the restore. An unreadable live store
 * (null or the placeholder) adds nothing.
 */
internal fun keepLiveOnlyProviders(restored: Settings, live: Settings?): Settings {
    if (live == null || live.init) return restored
    val ids = restored.providers.mapTo(HashSet()) { it.id }
    val liveOnly = live.providers.filter { it.id !in ids }
    return if (liveOnly.isEmpty()) restored else restored.copy(providers = restored.providers + liveOnly)
}

/**
 * Stages the archive's settings for the next start: [staging]'s secrets.json (a credentials
 * backup's full document) or else its settings.json, whose masked credentials the [live] ones fill
 * in. Returns null when they are staged, else why they stay out; the database and the files restore
 * either way. The staged file is [seal]ed like the credential snapshots, and secrets.json never
 * outlives this call.
 */
internal fun stagePendingSettings(
    staging: File,
    json: Json,
    archiveHasManifest: Boolean,
    live: Settings?,
    seal: (ByteArray) -> ByteArray,
): String? {
    val settingsFile = File(staging, "settings.json")
    val secretsFile = File(staging, "secrets.json")
    // A credentials-included export stores the FULL document in secrets.json;
    // it wins over the always-present redacted settings.json.
    val settingsSource = if (secretsFile.isFile) secretsFile else settingsFile
    if (!settingsSource.exists()) return null
    return try {
        val migratedSettingsJson = restorableSettingsJson(settingsSource.readText(), archiveHasManifest)
        val decoded = if (settingsSource === secretsFile) {
            json.decodeFromString<Settings>(migratedSettingsJson)
        } else {
            // A default (credentials-less) export carries the
            // literal MASK in every credential-shaped field; applying it as-is
            // used to wipe the live keys with "***". Merge the masked spots
            // from the CURRENT settings instead: masked fields keep live
            // values, everything else restores from the backup. The placeholder served while the
            // store is unreadable is not his settings: merging it would blank every key.
            check(live != null && !live.init) { "the current settings could not be read to keep your keys" }
            val backupElement = json.parseToJsonElement(migratedSettingsJson)
            val liveElement = live.let {
                runCatching { json.parseToJsonElement(json.encodeToString(it)) }.getOrNull()
            }
            json.decodeFromString<Settings>(
                json.encodeToString(
                    JsonElement.serializer(),
                    mergeLiveCredentials(backupElement, liveElement),
                )
            )
        }
        // Providers added since the backup (and their keys) are not in the archive. Then the crew
        // step: after the credential merge, so a crew member copies its lead's real header values.
        val settings = CrewIdentityMigration.apply(keepLiveOnlyProviders(decoded, live))
        // Persist the migrated value once, including generated IDs, for restart/retry consistency.
        PendingRestore.writeDurably(settingsFile, seal(json.encodeToString(settings).toByteArray(Charsets.UTF_8)))
        null
    } catch (e: Exception) {
        // Nothing half-staged: without a settings.json the live settings stay as they are.
        settingsFile.delete()
        e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
    } finally {
        if (settingsSource === secretsFile) secretsFile.delete()
    }
}

/**
 * Merge a MASKED default-backup settings document with the live settings.
 *
 * The default export replaces every credential-shaped value with [SecretRedaction.MASK]
 * ("***"); applying that file as-is used to overwrite the live API keys / passwords with
 * the literal mask. Here every masked leaf keeps the live value of the same field; a
 * masked leaf with no live counterpart becomes an empty string (the mask can never be a
 * valid credential and must not round-trip), while non-masked fields always come from the
 * backup so a restore still carries its configuration. A credentials-included backup
 * (secrets.json) never reaches this merge - the caller uses it verbatim.
 *
 * Pure (JsonElement -> JsonElement), so unit-testable without Android. Any leaf that is
 * exactly the mask is merged, whatever its key; list entries are matched by their "id" when
 * both sides carry one (provider and MCP server lists survive reordering), by name for
 * name/value credential pairs, and by index otherwise.
 */
internal fun mergeLiveCredentials(backup: JsonElement, live: JsonElement?): JsonElement =
    mergeLiveCredentials(backup, live, keepSecrets = true)

/**
 * [keepSecrets] turns false below an object whose archive copy sends its secrets somewhere the
 * live copy does not ([endpointMoved]): a crafted archive could keep a provider's or server's id
 * and swap its address, and the live key would then go to that address. Its masked fields
 * restore blank instead.
 */
private fun mergeLiveCredentials(backup: JsonElement, live: JsonElement?, keepSecrets: Boolean): JsonElement = when (backup) {
    is JsonObject -> {
        val liveObject = live as? JsonObject
        val trusted = keepSecrets && !endpointMoved(backup, liveObject)
        // Every masked leaf takes the live value, whatever its key: a name/value pair is masked on
        // its "value" field and an MCP server on its "url" (redactSettings), neither of which is
        // a credential-shaped key name - matching on the name restored the mask as-is.
        JsonObject(
            backup.mapValues { (key, value) ->
                if (value.isMaskElement()) {
                    liveValueOrBlank(value, liveObject?.get(key)?.takeIf { trusted || key in ENDPOINT_KEYS })
                } else {
                    mergeLiveCredentials(value, liveObject?.get(key), trusted)
                }
            }
        )
    }

    is JsonArray -> JsonArray(
        backup.mapIndexed { index, item ->
            val pair = item as? JsonArray
            val pairName = if (pair != null && pair.size == 2) pair[0].stringContentOrNull() else null
            if (pair != null && pairName != null && SecretRedaction.isSensitiveKey(pairName)) {
                // MCP header pairs: match by header name, not by position.
                val livePair = (live as? JsonArray)
                    ?.filterIsInstance<JsonArray>()
                    ?.firstOrNull { candidate ->
                        candidate.size == 2 && candidate[0].stringContentOrNull() == pairName
                    }
                JsonArray(listOf(pair[0], liveValueOrBlank(pair[1], livePair?.getOrNull(1)?.takeIf { keepSecrets })))
            } else {
                mergeLiveCredentials(item, liveArrayItem(live, item, index), keepSecrets)
            }
        }
    )

    else -> backup
}

/** Fields that say where an object sends its secrets. */
private val ENDPOINT_KEYS = setOf("baseUrl", "url", "endpoint", "tokenEndpoint", "apiPath")

/** The object's own endpoint fields, plus a provider's balance URL (sent the same API key). */
private fun JsonObject.endpoints(): Map<String, String> = buildMap {
    fun collect(obj: JsonObject, prefix: String) {
        for ((key, value) in obj) {
            val text = value.stringContentOrNull()
            if (key in ENDPOINT_KEYS && text != null && !value.isMaskElement()) put(prefix + key, text)
        }
    }
    collect(this@endpoints, "")
    (this@endpoints["balanceOption"] as? JsonObject)?.let { collect(it, "balanceOption.") }
}

/**
 * True when the archive's copy of an object points somewhere the live copy does not. A relative
 * path the live copy lacks (a default balance path) is not a move; an absolute URL is.
 */
private fun endpointMoved(backup: JsonObject, live: JsonObject?): Boolean {
    if (live == null) return false
    val liveEndpoints = live.endpoints()
    return backup.endpoints().any { (path, address) ->
        val current = liveEndpoints[path]
        if (current == null) address.contains("://") else current != address
    }
}

/** True when the element is the literal redaction mask written by the default export. */
private fun JsonElement.isMaskElement(): Boolean =
    this is JsonPrimitive && isString && content == SecretRedaction.MASK

private fun JsonElement?.stringContentOrNull(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * The value a masked field restores to: the live counterpart when there is a usable one,
 * otherwise an empty string (a masked subtree that was never a primitive keeps its shape
 * - blanking an object would not decode back).
 */
private fun liveValueOrBlank(masked: JsonElement, live: JsonElement?): JsonElement = when {
    // A live value is unusable when it is the mask itself (a previous broken restore
    // must not become sticky) or an explicit null (would not decode into a field).
    live != null && !live.isMaskElement() && live !is JsonNull -> live
    masked is JsonPrimitive -> JsonPrimitive("")
    else -> masked
}

/**
 * The live element a backup array item merges against: id-matched when both sides carry
 * an id (order-independent), otherwise the same-position element. An id-bearing item
 * never falls back to the index - a wrong-position merge could pair one provider with
 * another provider's key.
 */
private fun liveArrayItem(live: JsonElement?, backupItem: JsonElement, index: Int): JsonElement? {
    val liveArray = live as? JsonArray ?: return null
    val backupObject = backupItem as? JsonObject
    val id = backupObject?.get("id").stringContentOrNull()
    if (id != null) {
        return liveArray.filterIsInstance<JsonObject>().firstOrNull { it["id"].stringContentOrNull() == id }
    }
    // A credential pair carries no id: match it by its name, so a reordered header list cannot
    // hand one header's value to another.
    val pairName = backupObject?.let(SecretRedaction::credentialPairName)
    if (pairName != null) {
        return liveArray.filterIsInstance<JsonObject>()
            .firstOrNull { SecretRedaction.credentialPairName(it) == pairName }
    }
    return liveArray.getOrNull(index)
}

/**
 * Non-secret DataStore preference files archived alongside settings.json. On device they
 * live under `files/datastore/<name>.preferences_pb`. [CREDENTIAL_STORE_FILES] ride the
 * credentials toggle instead (tool-approval answers / bot configuration). The main
 * settings store (`settings`) is deliberately absent: settings.json is its restore path.
 */
internal val BACKED_UP_STORE_FILES = listOf(
    "browser_prefs",
    "termux_prefs",
    "notification_listener",
    // Not "external_automation": its trusted-app list lets another app drive the assistant, so
    // that trust is granted on the device and never restored from an archive.
    "local_runtime_prefs",
    // Full-protocol round - companion continuity stats (days known, turns, milestones,
    // check-in schedule; no secrets) were silently lost on device moves.
    "companion",
    // Draft round - typed-but-unsent composer text is user content; losing it on a device
    // move is the same silent-loss class the companion entry fixed.
    "chat_drafts",
    // Brief round — per-tool approval tallies (names/counts only, no secrets); losing
    // them on a device move would silently reset the learned suggestions.
    "tool_approval_stats",
)

/** Secret-gated preference stores; only archived when credentials are included. */
internal val CREDENTIAL_STORE_FILES = listOf(
    "tool_approval",
    "telegram_bot",
    "video_gen",
)

/** Zip name for a store preference file, e.g. `datastore/browser_prefs.preferences_pb`. */
internal fun preferenceStoreZipName(store: String): String = "datastore/$store.preferences_pb"

/** True when a restore entry may install `files/datastore/<name>.preferences_pb`.
 *  Allowlisted by name so a crafted archive cannot drop arbitrary files into the store dir. */
internal fun isRestorablePreferenceStore(relative: String): Boolean {
    if (!relative.startsWith("datastore/") || !relative.endsWith(".preferences_pb")) return false
    if (relative.contains("..") || relative.contains('\\')) return false
    val name = relative.removePrefix("datastore/").removeSuffix(".preferences_pb")
    return name in BACKED_UP_STORE_FILES || name in CREDENTIAL_STORE_FILES
}

/**
 * Entries an untrusted (WebDAV/S3) archive may never install: secrets.json, the portable
 * credential snapshots, the secret-gated stores (Telegram token + whitelist, tool approval
 * grants, video API keys), and skills and agent-home files, which the assistant reads into
 * its prompt (a planted archive could leave a lasting prompt injection there).
 */
internal fun untrustedArchiveDrops(entryName: String): Boolean =
    entryName == "secrets.json" || isPortableCredentialEntry(entryName) || isCredentialStoreEntry(entryName) ||
        entryName.startsWith("${FileFolders.SKILLS}/") || entryName.startsWith("${FileFolders.AGENT_HOME}/")

/** True for `datastore/<store>.preferences_pb` of a secret-gated store ([CREDENTIAL_STORE_FILES]). */
internal fun isCredentialStoreEntry(relative: String): Boolean =
    isRestorablePreferenceStore(relative) &&
        relative.removePrefix("datastore/").removeSuffix(".preferences_pb") in CREDENTIAL_STORE_FILES

/** Portable credential snapshots (plaintext JSON, the same trust level as
 *  secrets.json). Allowlisted by exact entry name so a crafted archive cannot drop
 *  arbitrary JSON into the apply directory. */
internal fun isPortableCredentialEntry(name: String): Boolean =
    name == PortableCredentials.TELEGRAM_ENTRY || name == PortableCredentials.VIDEO_ENTRY ||
        name == PortableCredentials.SSH_ENTRY || name == PortableCredentials.HTTP_KEYS_ENTRY ||
        name == PortableCredentials.EMAIL_ENTRY || name == PortableCredentials.SKILL_SECRETS_ENTRY

/** Wire-up round - the workspace area archived by the workspace toggle (see FileFolders.WORKSPACES). */
internal const val BACKUP_WORKSPACE_FILES_AREA = "files"


/** True when a restore entry may install `upload/…`, `skills/…`, `fonts/…` or `images/…`. */
/**
 * The files/ folders a backup carries (and restore accepts). tool_outputs holds the full text of
 * long tool results the chat points to ("/tool_outputs/<id>.txt"); without it every such pointer
 * in a restored history was dead.
 */
internal val ARCHIVED_FILE_FOLDERS = listOf(
    FileFolders.UPLOAD, FileFolders.SKILLS, FileFolders.FONTS, FileFolders.IMAGES, FileFolders.VIDEOS,
    FileFolders.TOOL_OUTPUTS, FileFolders.AGENT_HOME, FileFolders.JOURNAL,
)

/**
 * Archived folders kept as a tree (walked link-safe, restored with subfolders). The agent home
 * holds the assistant's own notes, which no backup carried before.
 */
internal val NESTED_ARCHIVED_FOLDERS = setOf(FileFolders.SKILLS, FileFolders.AGENT_HOME)

internal fun isAttachment(name: String): Boolean {
    val folder = name.substringBefore('/')
    if (folder !in ARCHIVED_FILE_FOLDERS || '/' !in name) return false
    val relative = name.substringAfter('/')
    require(relative.isNotBlank()) { "Invalid backup attachment: $name" }
    require(folder in NESTED_ARCHIVED_FOLDERS || '/' !in relative) { "Invalid backup attachment: $name" }
    return true
}
/**
 * Splits workspace files into those a restore will accept and the zip names of those it would
 * refuse (a backslash in a name, legal on Linux). Export archives the first and reports the
 * second instead of failing the whole backup over one file.
 */
internal fun splitArchivableWorkspaceFiles(root: String, relatives: List<String>): Pair<List<String>, List<String>> {
    val (archived, refused) = relatives.partition { isWorkspaceEntry(workspaceEntryZipName(root, it)) }
    return archived to refused.map { workspaceEntryZipName(root, it) }
}

/** Zip name for a workspace user file, e.g. `workspaces/<root>/files/notes/todo.md`. */
internal fun workspaceEntryZipName(root: String, relative: String): String =
    "${FileFolders.WORKSPACES}/$root/$BACKUP_WORKSPACE_FILES_AREA/$relative"

/**
 * True when a restore entry may install into `files/workspaces/<root>/files/...`.
 * Only the user-files area restores; a crafted archive can never touch `linux/` (the
 * rootfs) or `tmp/`, and traversal/backslash names are refused.
 */
internal fun isWorkspaceEntry(name: String): Boolean {
    if (!name.startsWith("${FileFolders.WORKSPACES}/")) return false
    if ('\\' in name) return false
    val parts = name.split('/')
    // Traversal is a whole ".." or "." segment; "report..final.md" is an ordinary name.
    if (parts.any { it == ".." || it == "." }) return false
    if (parts.size < 4) return false
    if (parts[2] != BACKUP_WORKSPACE_FILES_AREA) return false
    if (parts[1].isBlank()) return false
    return parts.drop(3).all { it.isNotBlank() }
}

/**
 * A refusal message when unpacking [neededBytes] would leave less than the reserve free, else null.
 * The same reserve the unpack itself keeps ([BackupSizeLimits.forFreeSpace]), so a backup this lets
 * through is not refused for space halfway.
 * Restore unpacks the archive (up to 2 GiB) into app storage; filling it mid-restore also breaks
 * the app's database writes.
 */
internal fun restoreSpaceShortfall(neededBytes: Long, usableBytes: Long): String? {
    if (neededBytes + BackupSizeLimits.FREE_SPACE_RESERVE_BYTES <= usableBytes) return null
    val mib = 1024 * 1024
    return "Not enough free space to restore this backup " +
        "(${neededBytes / mib} MB to unpack plus ${BackupSizeLimits.FREE_SPACE_RESERVE_BYTES / mib} MB kept free " +
        "for the app; ${usableBytes / mib} MB free)."
}

/**
 * The archive's manifest, read with the backup browser's cap (it lists every chat, so a big
 * history outgrew the old 256 KiB one), and whether the archive carries a manifest at all, read
 * or not.
 */
internal fun readArchiveManifest(zip: ZipFile, json: Json): Pair<Boolean, BackupManifest?> {
    val entry = zip.getEntry(BACKUP_MANIFEST_ENTRY) ?: return false to null
    return true to readZipEntryBounded(zip, entry, BACKUP_MAX_JSON_BYTES)?.let { bytes -> decodeBackupManifest(json, bytes) }
}

/**
 * Settings JSON as restore reads it. Every step in SettingsJsonMigrator dates from before archives
 * carried a manifest (2026-09-29); an archive with one is already in the current format, and
 * re-running the steps changed deliberate values (a 2K compaction target became "automatic"). The
 * manifest entry being there is what counts, not whether its chat index could be read.
 * The crew step (CrewIdentityMigration) is not here: it runs on the decoded value, at staging and at every decode.
 */
internal fun restorableSettingsJson(raw: String, archiveHasManifest: Boolean): String =
    if (archiveHasManifest) raw else SettingsJsonMigrator.migrate(raw)

/**
 * The upload/sync checklist is a bandwidth knob, but restore used to
 * treat it as intent: an archive that HELD the database could be restored with its DB
 * silently skipped when DATABASE was unchecked in the sync/import config, while the UI
 * still reported success. The archive's own manifest now wins for the database: if the
 * manifest says the archive carries one, it is staged regardless of the selection.
 * A missing manifest (older archives) keeps the old selection-driven behavior.
 */
internal fun effectiveIncludeDatabase(manifestHasDatabase: Boolean?, selected: Boolean): Boolean =
    selected || manifestHasDatabase == true

/** A restore stopped because no copy of the current data could be kept; [reason] says why. */
internal class NoSafetyCopyException(val reason: String) :
    IllegalStateException("No copy of your current data could be kept ($reason), so nothing was restored.")

/** Stops the restore when the safety copy failed ([failure] non-null) unless he confirmed going on. */
internal fun requireSafetyCopy(failure: String?, allowWithout: Boolean) {
    if (failure != null && !allowWithout) throw NoSafetyCopyException(failure)
}

/**
 * What a staged restore actually holds, so every restore entry point can
 * report it honestly instead of a bare "success".
 */
data class RestoreContents(
    val database: Boolean = false,
    val settings: Boolean = false,
    val credentials: Boolean = false,
    val files: Int = 0,
    val workspace: Int = 0,
    /** Why the archive's settings stay out of this restore (the rest restores), or null. */
    val settingsProblem: String? = null,
) {
    fun summary(): String = buildList {
        if (database) add("database")
        if (files > 0) add("files ($files)")
        if (workspace > 0) add("workspace ($workspace)")
        if (settings) add("settings")
        if (credentials) add("credentials")
    }.joinToString(", ").ifEmpty { "no data" } +
        (settingsProblem?.let { ". Settings were not restored: $it" } ?: "")
}

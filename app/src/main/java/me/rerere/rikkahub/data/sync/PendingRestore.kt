package me.rerere.rikkahub.data.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.common.android.Logging
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

/** How many quarantined failed-* payloads stay on disk for inspection. */
private const val FAILED_RESTORE_KEEP = 2

/** How long the files a completed restore replaced (replaced-<ms>/originals) are kept. */
private const val REPLACED_KEEP_MS = 7L * 24 * 60 * 60 * 1000

/**
 * Staged restores live outside cache and are installed before any database/settings consumers start.
 * The journal and atomic moves allow an interrupted installation to resume on the next launch.
 */
internal class PendingRestore(
    private val root: File,
    private val databaseFile: File,
    private val filesDir: File,
    /** Reads the staged settings.json (restore stages it sealed; an older build's is plain JSON). */
    private val openSettings: (ByteArray) -> String = { it.toString(Charsets.UTF_8) },
) {
    private val pending get() = File(root, "pending")

    fun createStagingDirectory(): File {
        check(!pending.exists()) { "A backup restore is already pending. Restart the app first." }
        check(root.isDirectory || root.mkdirs()) { "Cannot create backup staging directory" }
        return Files.createTempDirectory(root.toPath(), "preparing-").toFile()
    }

    fun publish(staging: File) {
        check(!pending.exists()) { "A backup restore is already pending. Restart the app first." }
        // When it was staged: one that never begins installing is dropped after a day (dropIfStale).
        File(staging, STAGED_AT).writeText(System.currentTimeMillis().toString())
        move(staging, pending)
    }

    /**
     * A staged restore that never began installing (no journal) and was staged more than
     * [STAGED_KEEP_MS] ago is quarantined (failed-*, credentials scrubbed) instead of being tried
     * again at every launch with no end. One that began installing is never dropped: its journal
     * and originals are the way back. True when it dropped one.
     */
    fun dropIfStale(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!pending.isDirectory || File(pending, "journal.json").exists()) return false
        val stagedAt = File(pending, STAGED_AT).takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull()
            ?: pending.lastModified()
        if (nowMs - stagedAt <= STAGED_KEEP_MS) return false
        val quarantined = File(root, "failed-${UUID.randomUUID()}")
        move(pending, quarantined)
        scrubCredentialPayloads(quarantined)
        return true
    }

    /** True when a restore is staged (or an interrupted one is waiting to resume). */
    fun hasPending(): Boolean = pending.isDirectory

    /** True when the staged payload contains a database to install (see [buildEntries]). */
    fun hasPendingDatabase(): Boolean {
        val dir = File(pending, "payload/database")
        return dir.isDirectory && dir.listFiles()?.isNotEmpty() == true
    }

    suspend fun apply(
        nowMs: Long = System.currentTimeMillis(),
        restoreSettings: suspend (String) -> Unit,
    ): Boolean {
        // Completed restores must never be replayed, even if cleanup was interrupted.
        root.listFiles()?.filter {
            it.name.startsWith("completed-") || it.name.startsWith("preparing-")
        }?.forEach { it.deleteRecursively() }
        // What a restore replaced is kept for a week, then dropped.
        root.listFiles()?.filter { it.name.startsWith(REPLACED_PREFIX) }?.forEach { replaced ->
            val at = replaced.name.removePrefix(REPLACED_PREFIX).toLongOrNull() ?: replaced.lastModified()
            if (nowMs - at > REPLACED_KEEP_MS) replaced.deleteRecursively()
        }
        // failed-* payloads are full copies (DB + files + settings); keep
        // the newest few so a recent failure stays inspectable, drop the rest.
        // Scrub plaintext credentials from every quarantined payload,
        // kept or dropped alike (settings.json + portable-datastore snapshots).
        root.listFiles()?.filter { it.name.startsWith("failed-") }
            ?.forEach { scrubCredentialPayloads(it) }
        root.listFiles()?.filter { it.name.startsWith("failed-") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(FAILED_RESTORE_KEEP)
            ?.forEach { it.deleteRecursively() }
        if (!pending.isDirectory) return false

        val journal = File(pending, "journal.json")
        val entries = if (journal.exists()) {
            // An existing journal may describe an interrupted installation and the pending
            // payload holds the only copy of the replaced originals. An
            // unreadable journal is QUARANTINED (the whole pending dir, payload + originals
            // included, is renamed to failed-*, retained for adb recovery) instead of left
            // in place - leaving it wedged made createStagingDirectory() refuse every
            // future restore, forever, because each launch re-threw the same decode error.
            // The only state change here is the rename; no live file is touched.
            try {
                Json.decodeFromString<List<RestoreEntry>>(journal.readText())
            } catch (e: Exception) {
                val quarantined = File(root, "failed-${UUID.randomUUID()}")
                move(pending, quarantined)
                scrubCredentialPayloads(quarantined)
                throw e
            }
        } else {
            try {
                buildEntries().also { writeDurably(journal, Json.encodeToString(it)) }
            } catch (e: Exception) {
                // No live files have been changed yet, so this restore can be safely rejected.
                val quarantined = File(root, "failed-${UUID.randomUUID()}")
                move(pending, quarantined)
                scrubCredentialPayloads(quarantined)
                throw RestoreFailedException(e)
            }
        }
        try {
            entries.forEach { entry ->
                val target = targetFile(entry.path)
                val original = File(pending, "originals/${entry.path}")
                val source = File(pending, "payload/${entry.path}")
                if (entry.install && !source.exists()) {
                    // A previous process already moved this source into place.
                    check(target.isFile) { "Interrupted restore is missing ${entry.path}" }
                } else {
                    if (entry.hadOriginal && !original.exists()) move(target, original)
                    if (entry.install) move(source, target)
                }
            }
            val settings = File(pending, "settings.json")
            if (settings.isFile) restoreSettings(openSettings(settings.readBytes()))
        } catch (e: Exception) {
            try {
                rollback(entries)
            } catch (rollbackError: Exception) {
                e.addSuppressed(rollbackError)
                // Do not start the app with a partially restored database. Keep the journal
                // and its originals for the next launch/no-crash recovery; the launch catch
                // reports it instead of crash-looping.
                throw e
            }
            val quarantined = File(root, "failed-${UUID.randomUUID()}")
            move(pending, quarantined)
            scrubCredentialPayloads(quarantined)
            throw RestoreFailedException(e)
        }

        // Commit by removing the pending name atomically before any live connection can be opened.
        // If this move fails, startup aborts and the next launch retries the same installation.
        val completed = File(root, "completed-${UUID.randomUUID()}")
        move(pending, completed)
        // Keep what this restore replaced for a week (a full undo of the database and of
        // files the pre-restore copy could not hold). Best-effort: the restore is already
        // committed, so a failed move only costs the undo.
        val originals = File(completed, "originals")
        if (originals.isDirectory) {
            runCatching { move(originals, File(root, "$REPLACED_PREFIX$nowMs/originals")) }
                .onFailure { Logging.log("PendingRestore", "could not keep what the restore replaced; it cannot be undone: ${it.message}") }
        }
        completed.deleteRecursively()
        return true
    }

    private fun buildEntries(): List<RestoreEntry> {
        val payload = File(pending, "payload")
        val paths = payload.walkTopDown().filter { it.isFile }.map {
            it.relativeTo(payload).invariantSeparatorsPath
        }.toList().sorted()
        val entries = paths.map { path ->
            RestoreEntry(path, install = true, hadOriginal = targetFile(path).exists())
        }.toMutableList()
        if (paths.contains("database/${databaseFile.name}")) {
            // The new database is standalone. Keep the old DB's sidecars with the old DB only.
            for (suffix in listOf("-wal", "-shm", "-journal")) {
                val path = "database/${databaseFile.name}$suffix"
                entries.add(0, RestoreEntry(path, install = false, hadOriginal = targetFile(path).exists()))
            }
        }
        return entries
    }

    private fun rollback(entries: List<RestoreEntry>) {
        entries.asReversed().forEach { entry ->
            val target = targetFile(entry.path)
            val original = File(pending, "originals/${entry.path}")
            val source = File(pending, "payload/${entry.path}")
            if (entry.install && !source.exists() && target.exists()) move(target, source)
            if (original.exists()) move(original, target)
        }
    }

    private fun targetFile(path: String): File {
        return when {
            path.startsWith("database/") -> {
                val name = path.removePrefix("database/")
                require(name in listOf(
                    databaseFile.name, databaseFile.name + "-wal",
                    databaseFile.name + "-shm", databaseFile.name + "-journal"
                )) {
                    "Invalid restore database path"
                }
                File(databaseFile.parentFile, name)
            }
            path.startsWith("files/") -> resolveInside(filesDir, path.removePrefix("files/"))
            else -> error("Invalid restore path: $path")
        }
    }

    @Serializable
    private data class RestoreEntry(val path: String, val install: Boolean, val hadOriginal: Boolean)

    companion object {
        private const val REPLACED_PREFIX = "replaced-"

        /** When a restore was staged (epoch ms), beside its payload. */
        private const val STAGED_AT = "staged_at"

        /** How long a staged restore that never installs is kept before it is dropped. */
        const val STAGED_KEEP_MS = 24L * 60 * 60 * 1000

        fun resolveInside(root: File, relativePath: String): File {
            require(relativePath.isNotBlank() && !relativePath.startsWith('/') &&
                '\\' !in relativePath && relativePath.split('/').none { it == ".." || it == "." }) {
                "Invalid backup file path: $relativePath"
            }
            val target = File(root, relativePath).canonicalFile
            require(target.path.startsWith(root.canonicalPath + File.separator)) {
                "Backup file is outside its target directory"
            }
            return target
        }

        /**
         * Quarantined payloads must not retain plaintext credentials:
         * a failed/aborted restore keeps `failed-*` dirs for inspection, and the merged
         * settings document + portable snapshots inside them carry keys in the clear.
         */
        fun scrubCredentialPayloads(quarantined: File) {
            File(quarantined, "settings.json").takeIf { it.isFile }?.delete()
            File(quarantined, "payload/files/${PortableCredentials.DIRECTORY}")
                .takeIf { it.isDirectory }?.deleteRecursively()
            // The staged DB copy is the biggest quarantine
            // artifact and can carry plaintext credentials (older/upstream archives predate
            // the SSH sealing); the journal + metadata stay for diagnosis.
            File(quarantined, "payload/database").takeIf { it.isDirectory }?.deleteRecursively()
        }

        fun writeDurably(file: File, text: String) = writeDurably(file, text.toByteArray(Charsets.UTF_8))

        fun writeDurably(file: File, bytes: ByteArray) {
            val temporary = File(file.parentFile, file.name + ".tmp")
            FileOutputStream(temporary).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            move(temporary, file)
        }

        /**
         * What completed restores replaced and still keep (the database the restore set aside, with
         * the chats written since the backup), newest first. A copy without a database is left out.
         */
        fun replacedCopies(root: File): List<ReplacedCopy> =
            root.listFiles().orEmpty()
                .filter { it.isDirectory && it.name.startsWith(REPLACED_PREFIX) }
                .mapNotNull { dir ->
                    val at = dir.name.removePrefix(REPLACED_PREFIX).toLongOrNull() ?: return@mapNotNull null
                    val database = File(dir, "originals/database")
                    if (!File(database, me.rerere.rikkahub.data.db.SQLiteConfiguration.DATABASE_NAME).isFile) return@mapNotNull null
                    ReplacedCopy(databaseFolder = database, replacedAtMs = at)
                }
                .sortedByDescending { it.replacedAtMs }

        private fun move(source: File, target: File) {
            val parent = requireNotNull(target.parentFile)
            check(parent.isDirectory || parent.mkdirs()) { "Cannot create restore directory" }
            Files.move(source.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            // Full-protocol follow-up (P-7): the content fsync in writeDurably makes the
            // temp FILE durable, but the rename's directory entry needs its own fsync.
            // Best-effort and intentionally silent on failure: directory fsync is
            // unsupported on some platforms (notably plain JVM/Windows), and the journal
            // is recoverable from the payload anyway - a failed force() must never break
            // a restore, and Log is not available in unit tests.
            runCatching {
                FileChannel.open(parent.toPath(), StandardOpenOption.READ).use { it.force(true) }
            }
        }
    }
}

/** A database a restore replaced, kept a week in [databaseFolder] (its rikka_hub file and WAL). */
internal data class ReplacedCopy(val databaseFolder: File, val replacedAtMs: Long)

/** Only thrown when original files are intact and the failed import has been isolated. */
internal class RestoreFailedException(cause: Exception) : Exception("Backup restore failed; original files restored", cause)

/**
 * The restore was refused before anything was installed (its pin wipe marker could not be
 * written): it is still staged and the next launch tries again. A re-import would be refused.
 */
internal class RestoreNotAppliedException(cause: Exception) : Exception("Backup restore not applied; still staged", cause)

/** A restore staged more than a day ago never installed; it was dropped (PendingRestore.dropIfStale). */
internal class RestoreDroppedException : Exception("A staged restore older than a day was dropped")

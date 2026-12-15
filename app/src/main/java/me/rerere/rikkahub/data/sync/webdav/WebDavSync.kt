package me.rerere.rikkahub.data.sync.webdav

import android.content.Context
import android.util.Log
import io.ktor.client.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.sync.BackupManager
import me.rerere.rikkahub.data.sync.MAX_REMOTE_BACKUPS
import me.rerere.rikkahub.data.sync.RemoteSafeBackupFolder
import me.rerere.rikkahub.data.sync.RestoreContents
import me.rerere.rikkahub.data.sync.SafeBackupPassphraseStore
import me.rerere.rikkahub.data.sync.copySafeBackupTo
import me.rerere.rikkahub.data.sync.openRemoteBackup
import me.rerere.rikkahub.data.sync.uploadSealedBackup
import me.rerere.rikkahub.data.sync.validateSyncEndpoint
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.utils.fileSizeToString
import java.io.File
import java.time.Instant

private const val TAG = "WebDavSync"

class WebDavSync(
    private val backupManager: BackupManager,
    private val context: Context,
    private val httpClient: HttpClient,
    /** Locks "Back up now" and opens what Restore downloads (see [uploadSealedBackup]). */
    private val passphraseStore: SafeBackupPassphraseStore,
) {
    /**
     * Every call sends the server login (Basic auth), the folder listing included: plain http to a
     * server on the internet is refused for all of them, a server on his own network is fine.
     */
    private fun getClient(config: WebDavConfig): WebDavClient {
        validateSyncEndpoint(config.url)?.let { throw IllegalArgumentException(it) }
        return WebDavClient(config, httpClient)
    }

    suspend fun testConnection(config: WebDavConfig) = withContext(Dispatchers.IO) {
        val client = getClient(config)
        // Test by listing the root directory
        client.propfind(depth = 0).getOrThrow()
        Log.i(TAG, "testConnection: Connection successful")
    }

    suspend fun backup(config: WebDavConfig) = withContext(Dispatchers.IO) {
        val client = getClient(config)
        uploadSealedBackup(
            passphrases = passphraseStore,
            build = { prepareBackupFile(config) },
            upload = { file ->
                // Ensure the backup directory exists
                client.ensureCollectionExists().getOrThrow()
                client.put(
                    path = file.name,
                    file = file,
                    contentType = "application/octet-stream"
                ).getOrThrow()
                Log.i(TAG, "backup: Uploaded ${file.name} encrypted (${file.length().fileSizeToString()})")
            },
        )
        pruneOldBackups(config)
    }

    /**
     * Copies the daily safe backup, already encrypted and checked, to the share as [name] as it
     * is, and rotates the older safe backups there like the phone folder ([copySafeBackupTo];
     * [rotate] false after a shrunk run). The in-app list shows plain exports only, so these are
     * downloaded by hand and restored through Import with the passphrase.
     */
    suspend fun uploadSafeBackup(config: WebDavConfig, file: File, name: String, keep: Int, rotate: Boolean) {
        withContext(Dispatchers.IO) {
            val client = getClient(config)
            client.ensureCollectionExists().getOrThrow()
            val folder = object : RemoteSafeBackupFolder {
                override suspend fun sizes(): Map<String, Long> =
                    client.list().getOrThrow().filter { !it.isCollection }.associate { it.displayName to it.contentLength }

                override suspend fun upload(name: String, file: File) {
                    client.put(path = name, file = file, contentType = "application/octet-stream").getOrThrow()
                }

                override suspend fun delete(name: String) {
                    client.delete(name).getOrThrow()
                }
            }
            copySafeBackupTo(folder, file, name, keep, rotate)
            Log.i(TAG, "uploadSafeBackup: uploaded $name (${file.length().fileSizeToString()})")
        }
    }

    /**
     * Keep only the newest [MAX_REMOTE_BACKUPS] of this app's dated archives. Best-effort: a
     * failed sweep must never fail the backup that just succeeded.
     */
    private suspend fun pruneOldBackups(config: WebDavConfig) {
        runCatching {
            val stale = remoteBackupsToDelete(listBackupFiles(config), { it.displayName }, { it.lastModified })
            stale.forEach { item ->
                deleteBackupFile(config, item)
                Log.i(TAG, "pruneOldBackups: deleted ${item.displayName}")
            }
        }.onFailure {
            Log.w(TAG, "pruneOldBackups failed", it)
        }
    }

    suspend fun listBackupFiles(config: WebDavConfig): List<WebDavBackupItem> = withContext(Dispatchers.IO) {
        val client = getClient(config)

        // Ensure the backup directory exists
        client.ensureCollectionExists().getOrThrow()

        val resources = client.list().getOrThrow()

        resources
            .filter { !it.isCollection && it.displayName.startsWith("backup_") && it.displayName.endsWith(".zip") }
            .map { resource ->
                WebDavBackupItem(
                    href = resource.href,
                    displayName = resource.displayName,
                    size = resource.contentLength,
                    lastModified = backupInstant(resource.lastModified, resource.displayName)
                )
            }
            .sortedByDescending { it.lastModified }
    }

    suspend fun restore(config: WebDavConfig, item: WebDavBackupItem): RestoreContents = withContext(Dispatchers.IO) {
        val client = getClient(config)
        val backupFile = File.createTempFile("restore-", ".zip", context.cacheDir)

        try {
            // Refuse before downloading when the cache cannot hold the
            // archive: the old path filled the cache and died mid-restore.
            val free = context.cacheDir.usableSpace
            if (item.size > 0 && free - item.size < 64L * 1024 * 1024) {
                error(
                    "Not enough free space to download this backup " +
                        "(${item.size.fileSizeToString()} needed, ${free.fileSizeToString()} free).",
                )
            }
            // Download backup file directly to file to avoid OOM
            Log.i(TAG, "restore: Downloading ${item.displayName}")
            client.downloadToFile(item.displayName, backupFile).getOrThrow()

            Log.i(TAG, "restore: Downloaded ${backupFile.length().fileSizeToString()}")

            // Encrypted since backups were sealed; an older plain one opens as it is.
            openRemoteBackup(backupFile, passphraseStore)
            restoreFromBackupFile(backupFile, config, fromCloud = true)
        } finally {
            // Clean up temp file
            if (backupFile.exists()) {
                backupFile.delete()
                Log.i(TAG, "restore: Cleaned up temporary backup file")
            }
        }
    }

    suspend fun deleteBackupFile(config: WebDavConfig, item: WebDavBackupItem) = withContext(Dispatchers.IO) {
        val client = getClient(config)
        client.delete(item.displayName).getOrThrow()
        Log.i(TAG, "deleteBackupFile: Deleted ${item.displayName}")
    }

    suspend fun restoreFromLocalFile(
        file: File,
        config: WebDavConfig,
        allowWithoutSafetyCopy: Boolean = false,
        /** The `.keys` folder of a pre-restore copy being restored, when it has one. */
        sealedStores: File? = null,
    ): RestoreContents =
        restoreFromBackupFile(
            file,
            config,
            fromCloud = false,
            allowWithoutSafetyCopy = allowWithoutSafetyCopy,
            sealedStores = sealedStores,
        )

    suspend fun prepareBackupFile(config: WebDavConfig): File {
        // Same guard as S3: no cleartext credentials on a remote share.
        me.rerere.rikkahub.data.sync.requireEncryptableCloudBackup(
            WebDavConfig.BackupItem.CREDENTIALS in config.items,
        )
        return backupManager.createBackup(
            includeDatabase = WebDavConfig.BackupItem.DATABASE in config.items,
            includeFiles = WebDavConfig.BackupItem.FILES in config.items,
            includeCredentials = WebDavConfig.BackupItem.CREDENTIALS in config.items,
            includeWorkspace = WebDavConfig.BackupItem.WORKSPACE in config.items,
        )
    }

    /**
     * The manual export. Unlike [prepareBackupFile] (the upload path) it may carry credentials,
     * but only when the caller will encrypt the file with [passphrase].
     */
    suspend fun prepareLocalExportFile(config: WebDavConfig, passphrase: String?): File {
        val includeCredentials = me.rerere.rikkahub.data.sync.requireEncryptedCredentialExport(
            includeCredentials = WebDavConfig.BackupItem.CREDENTIALS in config.items,
            passphrase = passphrase,
        )
        return backupManager.createBackup(
            includeDatabase = WebDavConfig.BackupItem.DATABASE in config.items,
            includeFiles = WebDavConfig.BackupItem.FILES in config.items,
            includeCredentials = includeCredentials,
            includeWorkspace = WebDavConfig.BackupItem.WORKSPACE in config.items,
        )
    }

    private suspend fun restoreFromBackupFile(
        backupFile: File,
        config: WebDavConfig,
        fromCloud: Boolean,
        allowWithoutSafetyCopy: Boolean = false,
        sealedStores: File? = null,
    ) = backupManager.stageRestore(
        archive = backupFile,
        includeDatabase = WebDavConfig.BackupItem.DATABASE in config.items,
        includeFiles = WebDavConfig.BackupItem.FILES in config.items,
        includeWorkspace = WebDavConfig.BackupItem.WORKSPACE in config.items,
        // A file pulled from the share is not authenticated; a local file the owner picked is.
        trustCredentials = !fromCloud,
        allowWithoutSafetyCopy = allowWithoutSafetyCopy,
        sealedStores = sealedStores,
    )

}

data class WebDavBackupItem(
    val href: String,
    val displayName: String,
    val size: Long,
    val lastModified: Instant,
)

/**
 * When is this remote archive from?
 *
 * `lastModified ?: Instant.EPOCH` looked like a harmless default and was a data-loss bug: the
 * list is sorted newest-first and [WebDavSync.pruneOldBackups] drops everything past the newest
 * [WebDavSync.MAX_REMOTE_BACKUPS], so a server that does not answer `getlastmodified` on PROPFIND
 * made EVERY archive look epoch-old - which puts the backup just uploaded at the FRONT of the
 * delete list. Retention then deleted exactly what the user had come to rely on.
 *
 * Order of truth: the server's header if present, else the timestamp the file NAME carries
 * (`backup_yyyyMMdd_HHmmss_<id>.zip`, written by BackupManager), else [Instant.MAX] - an archive
 * of unknown age is never pruned, because deleting a good backup is worse than keeping an extra
 * one.
 */
internal fun backupInstant(lastModified: Instant?, displayName: String): Instant {
    if (lastModified != null) return lastModified
    return timestampFromBackupName(displayName) ?: Instant.MAX
}

/**
 * The remote archives retention deletes: past the newest [keep] of this app's dated archives.
 * A name without the app's timestamp (another app's file, or one renamed by hand) neither
 * counts toward [keep] nor is ever deleted.
 */
internal fun <T> remoteBackupsToDelete(
    items: List<T>,
    name: (T) -> String,
    at: (T) -> Instant,
    keep: Int = MAX_REMOTE_BACKUPS,
): List<T> =
    items.filter { timestampFromBackupName(name(it)) != null }.sortedByDescending(at).drop(keep)

/** `backup_20261029_153000_ab12cd.zip` -> that local time as an instant. */
internal fun timestampFromBackupName(displayName: String): Instant? {
    val stem = displayName.removePrefix("backup_").substringBefore('.')
    val stamp = stem.take(15) // yyyyMMdd_HHmmss
    if (stamp.length != 15 || stamp[8] != '_') return null
    return runCatching {
        java.time.LocalDateTime.parse(
            stamp,
            java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"),
        ).atZone(java.time.ZoneId.systemDefault()).toInstant()
    }.getOrNull()
}

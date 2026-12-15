package me.rerere.rikkahub.data.sync

import android.content.Context
import android.util.Log
import io.ktor.client.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.sync.s3.S3Client
import me.rerere.rikkahub.data.sync.s3.S3Object
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.data.sync.webdav.remoteBackupsToDelete
import me.rerere.rikkahub.utils.fileSizeToString
import java.io.File
import java.time.Instant

private const val TAG = "S3Sync"

/** The bucket folder every backup goes to, plain exports and safe backups alike. */
private const val S3_BACKUP_FOLDER = "rikkahub_backups/"

/** Safe backups in that folder; the listing of plain exports never shows them. */
private const val SAFE_BACKUP_KEY_PREFIX = S3_BACKUP_FOLDER + SAFE_BACKUP_PREFIX

class S3Sync(
    private val backupManager: BackupManager,
    private val context: Context,
    private val httpClient: HttpClient,
    /** Locks "Back up now" and opens what Restore downloads (see [uploadSealedBackup]). */
    private val passphraseStore: SafeBackupPassphraseStore,
) {
    /**
     * Every call signs with the access key and carries the archive or the listing: plain http to a
     * server on the internet is refused for all of them, a server on his own network is fine.
     */
    private fun getS3Client(config: S3Config): S3Client {
        validateSyncEndpoint(config.endpoint)?.let { throw IllegalArgumentException(it) }
        return S3Client(config, httpClient)
    }

    suspend fun testS3(config: S3Config) = withContext(Dispatchers.IO) {
        val client = getS3Client(config)
        // Test by listing objects with max 1 result
        client.listObjects(maxKeys = 1).getOrThrow()
        Log.i(TAG, "testS3: Connection successful")
    }

    suspend fun backupToS3(config: S3Config) = withContext(Dispatchers.IO) {
        val client = getS3Client(config)
        uploadSealedBackup(
            passphrases = passphraseStore,
            build = { prepareBackupFile(config) },
            upload = { file ->
                client.putObject(
                    key = "rikkahub_backups/${file.name}",
                    file = file,
                    contentType = "application/octet-stream"
                ).getOrThrow()
                Log.i(TAG, "backupToS3: Uploaded ${file.name} encrypted (${file.length().fileSizeToString()})")
            },
        )
        pruneOldBackups(config)
    }

    /**
     * Copies the daily safe backup, already encrypted and checked, to the bucket as [name] as it
     * is, and rotates the older safe backups there like the phone folder ([copySafeBackupTo];
     * [rotate] false after a shrunk run). The in-app list shows plain exports only, so these are
     * downloaded by hand and restored through Import with the passphrase.
     */
    suspend fun uploadSafeBackup(config: S3Config, file: File, name: String, keep: Int, rotate: Boolean) {
        withContext(Dispatchers.IO) {
            val client = getS3Client(config)
            val folder = object : RemoteSafeBackupFolder {
                override suspend fun sizes(): Map<String, Long> {
                    val sizes = mutableMapOf<String, Long>()
                    var token: String? = null
                    do {
                        val page = client.listObjects(
                            prefix = SAFE_BACKUP_KEY_PREFIX,
                            maxKeys = 1000,
                            continuationToken = token,
                        ).getOrThrow()
                        page.objects.forEach { sizes[it.key.substringAfterLast("/")] = it.size }
                        token = if (page.isTruncated) page.nextContinuationToken else null
                    } while (token != null)
                    return sizes
                }

                override suspend fun upload(name: String, file: File) {
                    client.putObject(key = "$S3_BACKUP_FOLDER$name", file = file, contentType = "application/octet-stream").getOrThrow()
                }

                override suspend fun delete(name: String) {
                    client.deleteObject("$S3_BACKUP_FOLDER$name").getOrThrow()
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
    private suspend fun pruneOldBackups(config: S3Config) {
        runCatching {
            remoteBackupsToDelete(listBackupFiles(config), { it.displayName }, { it.lastModified }).forEach { item ->
                deleteS3BackupFile(config, item)
                Log.i(TAG, "pruneOldBackups: deleted ${item.displayName}")
            }
        }.onFailure {
            Log.w(TAG, "pruneOldBackups failed", it)
        }
    }

    suspend fun listBackupFiles(config: S3Config): List<S3BackupItem> = withContext(Dispatchers.IO) {
        val client = getS3Client(config)
        // Follow continuation tokens: a bucket with >1000 objects used to silently
        // truncate the list, hiding backups (and breaking the retention sweep).
        val objects = mutableListOf<S3Object>()
        var token: String? = null
        do {
            val page = client.listObjects(
                prefix = "rikkahub_backups/",
                maxKeys = 1000,
                continuationToken = token,
            ).getOrThrow()
            objects += page.objects
            token = if (page.isTruncated) page.nextContinuationToken else null
        } while (token != null)

        s3BackupItems(objects)
    }

    suspend fun restoreFromS3(config: S3Config, item: S3BackupItem): RestoreContents = withContext(Dispatchers.IO) {
        val client = getS3Client(config)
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
            Log.i(TAG, "restoreFromS3: Downloading ${item.displayName}")
            client.downloadObjectToFile(item.key, backupFile).getOrThrow()

            Log.i(TAG, "restoreFromS3: Downloaded ${backupFile.length().fileSizeToString()}")

            // Encrypted since backups were sealed; an older plain one opens as it is.
            openRemoteBackup(backupFile, passphraseStore)
            restoreFromBackupFile(backupFile, config)
        } finally {
            // Clean up temp file
            if (backupFile.exists()) {
                backupFile.delete()
                Log.i(TAG, "restoreFromS3: Cleaned up temporary backup file")
            }
        }
    }

    suspend fun deleteS3BackupFile(config: S3Config, item: S3BackupItem) = withContext(Dispatchers.IO) {
        val client = getS3Client(config)
        client.deleteObject(item.key).getOrThrow()
        Log.i(TAG, "deleteS3BackupFile: Deleted ${item.key}")
    }

    suspend fun prepareBackupFile(config: S3Config): File {
        // Refuse a cleartext credential upload instead of shipping it.
        requireEncryptableCloudBackup(S3Config.BackupItem.CREDENTIALS in config.items)
        return backupManager.createBackup(
            includeDatabase = S3Config.BackupItem.DATABASE in config.items,
            includeFiles = S3Config.BackupItem.FILES in config.items,
            includeCredentials = S3Config.BackupItem.CREDENTIALS in config.items,
            includeWorkspace = S3Config.BackupItem.WORKSPACE in config.items,
        )
    }

    private suspend fun restoreFromBackupFile(backupFile: File, config: S3Config) = backupManager.stageRestore(
        archive = backupFile,
        includeDatabase = S3Config.BackupItem.DATABASE in config.items,
        includeFiles = S3Config.BackupItem.FILES in config.items,
        includeWorkspace = S3Config.BackupItem.WORKSPACE in config.items,
        // Pulled from the bucket: not authenticated, so no credentials or trust lists.
        trustCredentials = false,
    )

}

data class S3BackupItem(
    val key: String,
    val displayName: String,
    val size: Long,
    val lastModified: Instant,
)

/**
 * The backup archives in an S3 listing, newest first. Some S3-compatible servers list objects
 * without LastModified; that used to count as 1970, so the backup just uploaded sorted last and
 * retention deleted it first. The time comes from the server, else from the file name, else the
 * archive counts as newest (see [me.rerere.rikkahub.data.sync.webdav.backupInstant]).
 */
internal fun s3BackupItems(objects: List<me.rerere.rikkahub.data.sync.s3.S3Object>): List<S3BackupItem> =
    objects
        .filter { it.key.startsWith("rikkahub_backups/backup_") && it.key.endsWith(".zip") }
        .map { obj ->
            val displayName = obj.key.substringAfterLast("/")
            S3BackupItem(
                key = obj.key,
                displayName = displayName,
                size = obj.size,
                lastModified = me.rerere.rikkahub.data.sync.webdav.backupInstant(obj.lastModified, displayName),
            )
        }
        .sortedByDescending { it.lastModified }

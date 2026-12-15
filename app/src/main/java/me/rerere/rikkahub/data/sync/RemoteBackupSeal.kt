package me.rerere.rikkahub.data.sync

import android.util.Log
import java.io.File
import java.security.GeneralSecurityException

private const val TAG = "RemoteBackupSeal"

internal const val REMOTE_BACKUP_NO_PASSPHRASE =
    "WebDAV and S3 backups are encrypted with your safe-backup passphrase, and none is set. " +
        "Set one in Settings > Backup and restore > Automatic > Passphrase, then back up again."

internal const val REMOTE_BACKUP_PASSPHRASE_UNREADABLE =
    "Your safe-backup passphrase could not be opened on this phone. " +
        "Set it again in Settings > Backup and restore > Automatic > Passphrase, then back up again."

internal const val REMOTE_RESTORE_NO_PASSPHRASE =
    "This backup is encrypted. Set your safe-backup passphrase on this phone " +
        "(Settings > Backup and restore > Automatic > Passphrase), then restore it again."

internal const val REMOTE_RESTORE_WRONG_PASSPHRASE =
    "This backup does not open with your safe-backup passphrase: it was made with another one, " +
        "or the file is damaged. Download it and restore it through Import with the passphrase it was made with."

/**
 * The WebDAV and S3 "Back up now": the archive [build] makes is locked with the safe-backup
 * passphrase ([BackupCipher], the cipher of the nightly safe backup) before [upload] sends it.
 * These used to upload the plain zip, every chat and memory readable on the server. With no
 * passphrase nothing is built or sent. The archive is deleted whatever happens.
 */
internal suspend fun uploadSealedBackup(
    passphrases: SafeBackupPassphraseStore,
    build: suspend () -> File,
    upload: suspend (File) -> Unit,
) {
    val passphrase = passphrases.read() ?: throw IllegalStateException(
        if (passphrases.isSet()) REMOTE_BACKUP_PASSPHRASE_UNREADABLE else REMOTE_BACKUP_NO_PASSPHRASE,
    )
    try {
        val file = build()
        try {
            BackupCipher.encrypt(file, passphrase)
            upload(file)
        } finally {
            if (file.exists() && !file.delete()) Log.w(TAG, "Could not delete temp backup ${file.name}")
        }
    } finally {
        passphrase.fill('\u0000')
    }
}

/**
 * Opens a backup downloaded from WebDAV or S3, in place: a sealed one is decrypted with the
 * safe-backup passphrase; an older plain archive stays as it is, so the backups he made
 * before they were encrypted still restore.
 */
internal fun openRemoteBackup(downloaded: File, passphrases: SafeBackupPassphraseStore) {
    if (!BackupCipher.isEncrypted(downloaded)) return
    val passphrase = passphrases.read() ?: throw IllegalStateException(REMOTE_RESTORE_NO_PASSPHRASE)
    try {
        BackupCipher.decrypt(downloaded, downloaded, passphrase)
    } catch (e: GeneralSecurityException) {
        throw IllegalStateException(REMOTE_RESTORE_WRONG_PASSPHRASE, e)
    } catch (e: IllegalArgumentException) {
        // A header cut short or out of range.
        throw IllegalStateException(REMOTE_RESTORE_WRONG_PASSPHRASE, e)
    } finally {
        passphrase.fill('\u0000')
    }
}

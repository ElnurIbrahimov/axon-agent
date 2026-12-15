package me.rerere.rikkahub.data.sync

import android.app.Application
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.data.sync.webdav.WebDavBackupItem
import me.rerere.rikkahub.data.sync.webdav.WebDavSync
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * A WebDAV server sends its Basic-auth password with every call, and listing even creates the
 * folder; Test connection said "connected" to a server every backup then refused. Every call to a
 * server on the internet over plain http is refused now, with what to change; a server on his own
 * network keeps working.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SyncServerHttpRuleTest {

    private val rig = ChatEngineRig()

    @After
    fun tearDown() = rig.close()

    private val refusal = "Plain http:// is refused for a server on the internet"

    private fun safeCopy() = java.io.File.createTempFile("safe-", ".axbk", rig.app.cacheDir).apply { writeBytes(ByteArray(16)) }

    @Test
    fun `every WebDAV call to a public http server is refused, a server at home is not`() {
        val webDav = rig.koin.get<WebDavSync>()
        val public = WebDavConfig(url = "http://dav.example.com/remote.php/dav", username = "sam", password = "garden")
        val item = WebDavBackupItem(href = "/dav/backup_1.zip", displayName = "backup_1.zip", size = 10, lastModified = Instant.EPOCH)
        val calls = mapOf<String, suspend () -> Unit>(
            "test connection" to { webDav.testConnection(public) },
            "list" to { webDav.listBackupFiles(public) },
            "restore" to { webDav.restore(public, item) },
            "delete" to { webDav.deleteBackupFile(public, item) },
            "back up" to { webDav.backup(public) },
            "safe backup copy" to { webDav.uploadSafeBackup(public, safeCopy(), "safe_1.axbk", keep = 3, rotate = true) },
        )
        for ((name, call) in calls) {
            val failure = rig.drive { runCatching { call() }.exceptionOrNull() }
            assertTrue("$name: $failure", failure?.message?.startsWith(refusal) == true)
        }

        // Nothing listens on port 1: the call goes out and fails there, not on the http rule.
        val home = WebDavConfig(url = "http://127.0.0.1:1/dav", username = "sam", password = "garden")
        val failure = rig.drive(timeoutMs = 20_000) { runCatching { webDav.listBackupFiles(home) }.exceptionOrNull() }
        assertFalse("$failure", failure?.message?.startsWith(refusal) == true)
    }

    @Test
    fun `every S3 call to a public http server is refused, a server at home is not`() {
        val s3 = rig.koin.get<S3Sync>()
        val public = S3Config(endpoint = "http://s3.example.com", accessKeyId = "key", secretAccessKey = "secret", bucket = "chats")
        val item = S3BackupItem(key = "rikkahub_backups/backup_1.zip", displayName = "backup_1.zip", size = 10, lastModified = Instant.EPOCH)
        val calls = mapOf<String, suspend () -> Unit>(
            "test connection" to { s3.testS3(public) },
            "list" to { s3.listBackupFiles(public) },
            "restore" to { s3.restoreFromS3(public, item) },
            "delete" to { s3.deleteS3BackupFile(public, item) },
            "back up" to { s3.backupToS3(public) },
            "safe backup copy" to { s3.uploadSafeBackup(public, safeCopy(), "safe_1.axbk", keep = 3, rotate = true) },
        )
        for ((name, call) in calls) {
            val failure = rig.drive { runCatching { call() }.exceptionOrNull() }
            assertTrue("$name: $failure", failure?.message?.startsWith(refusal) == true)
        }

        val home = S3Config(endpoint = "http://127.0.0.1:1", accessKeyId = "key", secretAccessKey = "secret", bucket = "chats")
        val failure = rig.drive(timeoutMs = 20_000) { runCatching { s3.listBackupFiles(home) }.exceptionOrNull() }
        assertFalse("$failure", failure?.message?.startsWith(refusal) == true)
    }
}

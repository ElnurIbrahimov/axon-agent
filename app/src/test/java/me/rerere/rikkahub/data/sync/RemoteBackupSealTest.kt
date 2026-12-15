package me.rerere.rikkahub.data.sync

import android.app.Application
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.crypto.KeyGenerator

/**
 * WebDAV and S3 "Back up now" used to upload the plain zip: every chat, memory and file readable
 * by anyone with the server. The upload is now locked with the safe-backup passphrase (the
 * nightly backup's cipher), a restore from the server opens it again, an older plain archive
 * still restores, and with no passphrase nothing leaves the phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteBackupSealTest {
    @get:Rule val temporary = TemporaryFolder()

    private val passphrase = "correct horse battery"
    private val marker = "a chat only he should read"
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun passphrases(set: Boolean): SafeBackupPassphraseStore =
        SafeBackupPassphraseStore(File(temporary.root, "safe_backup_pass.enc"), SecretKeyProvider { key }).also {
            if (set) it.write(passphrase.toCharArray())
        }

    private fun plainArchive(name: String = "backup_20261212_120000_ab12cd.zip"): File {
        val archive = File(temporary.root, name)
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("settings.json"))
            zip.write("""{"note":"$marker"}""".toByteArray())
            zip.closeEntry()
        }
        return archive
    }

    private fun ByteArray.startsLikeZip(): Boolean =
        size >= 4 && this[0] == 'P'.code.toByte() && this[1] == 'K'.code.toByte() && this[2] == 3.toByte() && this[3] == 4.toByte()

    private fun ByteArray.holds(text: String): Boolean = String(this, Charsets.ISO_8859_1).indexOf(text) >= 0

    @Test
    fun `the upload is encrypted, not the plain zip, and the restore opens it again`() = runBlocking {
        val store = passphrases(set = true)
        val archive = plainArchive()
        val plain = archive.readBytes()
        var uploaded: ByteArray? = null

        uploadSealedBackup(store, build = { archive }, upload = { file -> uploaded = file.readBytes() })

        val sent = uploaded!!
        assertFalse("what reaches the server is not a zip", sent.startsLikeZip())
        assertFalse("nothing of the chats is readable in it", sent.holds(marker))
        assertFalse("the temp archive is gone", archive.exists())

        val downloaded = File(temporary.root, "restore-1.zip").apply { writeBytes(sent) }
        assertTrue(BackupCipher.isEncrypted(downloaded))
        openRemoteBackup(downloaded, store)

        assertArrayEquals("the restore gets the archive back byte for byte", plain, downloaded.readBytes())
        ZipFile(downloaded).use { assertNotNull(it.getEntry("settings.json")) }
    }

    @Test
    fun `an older plain backup on the server still restores as it is`() {
        val downloaded = plainArchive("restore-2.zip")
        val before = downloaded.readBytes()

        openRemoteBackup(downloaded, passphrases(set = false))

        assertArrayEquals(before, downloaded.readBytes())
    }

    @Test
    fun `with no safe-backup passphrase nothing is built or sent`() {
        var built = false
        var sent = false

        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                uploadSealedBackup(
                    passphrases(set = false),
                    build = { built = true; plainArchive() },
                    upload = { sent = true },
                )
            }
        }

        assertEquals(REMOTE_BACKUP_NO_PASSPHRASE, error.message)
        assertFalse(built)
        assertFalse(sent)
    }

    @Test
    fun `a failed upload still deletes the temp archive`() {
        val archive = plainArchive()

        assertThrows(java.io.IOException::class.java) {
            runBlocking {
                uploadSealedBackup(passphrases(set = true), build = { archive }, upload = { throw java.io.IOException("server gone") })
            }
        }

        assertFalse(archive.exists())
    }

    @Test
    fun `a backup locked with another passphrase says so and stays as it was`() {
        val downloaded = plainArchive("restore-3.zip")
        BackupCipher.encrypt(downloaded, "another passphrase".toCharArray())
        val sealed = downloaded.readBytes()

        val error = assertThrows(IllegalStateException::class.java) {
            openRemoteBackup(downloaded, passphrases(set = true))
        }

        assertEquals(REMOTE_RESTORE_WRONG_PASSPHRASE, error.message)
        assertArrayEquals(sealed, downloaded.readBytes())
        assertNull(temporary.root.listFiles()!!.firstOrNull { it.name.endsWith(".dec.tmp") })
    }

    @Test
    fun `an encrypted backup on a phone with no passphrase asks for it`() {
        val downloaded = plainArchive("restore-4.zip")
        BackupCipher.encrypt(downloaded, passphrase.toCharArray())

        val error = assertThrows(IllegalStateException::class.java) {
            openRemoteBackup(downloaded, passphrases(set = false))
        }

        assertEquals(REMOTE_RESTORE_NO_PASSPHRASE, error.message)
    }
}

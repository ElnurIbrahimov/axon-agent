package me.rerere.rikkahub.data.sync

import java.io.File
import java.security.GeneralSecurityException
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.ui.pages.backup.encryptBackupIfAsked
import me.rerere.rikkahub.ui.pages.backup.withDecryptedBackup
import me.rerere.rikkahub.ui.pages.backup.STORED_PASSPHRASE_FAILED
import me.rerere.rikkahub.ui.pages.backup.withReadableArchive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M38 - passphrase encryption for manual backup archives. */
class BackupCipherTest {

    private fun tempFile(name: String, bytes: ByteArray? = null): File {
        val dir = createTempDirectory("cipher-test").toFile()
        return File(dir, name).also { if (bytes != null) it.writeBytes(bytes) }
    }

    private val payload = "rikkahub backup payload".toByteArray() + ByteArray(512) { it.toByte() }

    @Test
    fun `encrypt round-trips through the envelope`() {
        val file = tempFile("backup.zip", payload)
        BackupCipher.encrypt(file, "correct horse".toCharArray())
        assertTrue(BackupCipher.isEncrypted(file))
        // Ciphertext is not the plaintext and carries the magic prefix.
        val encrypted = file.readBytes()
        assertFalse(encrypted.size == payload.size)
        assertTrue(encrypted.copyOfRange(0, 8).toString(Charsets.US_ASCII) == "RKHUBBK3")

        val out = tempFile("out.zip")
        BackupCipher.decrypt(file, out, "correct horse".toCharArray())
        assertTrue(out.readBytes().contentEquals(payload))
    }

    @Test
    fun `plain zips are not detected as encrypted`() {
        val file = tempFile("plain.zip", "PK\u0003\u0004rest".toByteArray())
        assertFalse(BackupCipher.isEncrypted(file))
    }

    @Test
    fun `wrong passphrase fails cleanly`() {
        val file = tempFile("backup.zip", payload)
        BackupCipher.encrypt(file, "right".toCharArray())
        val out = tempFile("out.zip")
        assertThrows(GeneralSecurityException::class.java) {
            BackupCipher.decrypt(file, out, "wrong".toCharArray())
        }
    }

    @Test
    fun `an export with a passphrase is encrypted and one without stays plain`() = runBlocking {
        val locked = tempFile("locked.zip", payload)
        encryptBackupIfAsked(locked, "correct horse")
        assertTrue(BackupCipher.isEncrypted(locked))

        val plain = tempFile("plain.zip", payload)
        encryptBackupIfAsked(plain, " ")
        assertTrue(plain.readBytes().contentEquals(payload))
    }

    @Test
    fun `restore reads an encrypted archive through a temp copy it removes afterwards`() = runBlocking {
        val file = tempFile("backup.zip", payload)
        BackupCipher.encrypt(file, "correct horse".toCharArray())
        var seen: File? = null

        val bytes = withDecryptedBackup(file, "correct horse") { source -> seen = source; source.readBytes() }

        assertTrue("the restore sees the original bytes", bytes.contentEquals(payload))
        assertFalse("the decrypted temp is removed", seen!!.exists())
        assertTrue("the archive itself stays", file.exists())
    }

    @Test
    fun `restore passes a plain archive through untouched`() = runBlocking {
        val file = tempFile("plain.zip", "PK\u0003\u0004rest".toByteArray())
        assertEquals(file, withDecryptedBackup(file, null) { it })
        assertTrue(file.exists())
    }

    @Test
    fun `restore with a wrong passphrase says so and leaves no temp behind`() {
        val file = tempFile("backup.zip", payload)
        BackupCipher.encrypt(file, "right".toCharArray())
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { withDecryptedBackup(file, "wrong") { error("not reached") } }
        }
        assertEquals("Wrong passphrase or corrupted archive", error.message)
        assertEquals(listOf("backup.zip"), file.parentFile!!.list()!!.toList())
    }

    @Test
    fun `restore of an encrypted archive asks for the passphrase first`() {
        val file = tempFile("backup.zip", payload)
        BackupCipher.encrypt(file, "right".toCharArray())
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { withDecryptedBackup(file, "") { error("not reached") } }
        }
        assertTrue(error.message!!.contains("enter its passphrase"))
    }

    @Test
    fun `an encrypted safe backup opens with the stored passphrase when none was typed`() = runBlocking {
        // The nightly safe backup is always encrypted, and its passphrase is already sealed on
        // the phone: browse and preview used to see an empty archive.
        val file = tempFile("axon_safe_20261127.zip", payload)
        BackupCipher.encrypt(file, "stored one".toCharArray())
        val stored = "stored one".toCharArray()

        val bytes = withReadableArchive(file, typed = null, stored = { stored }) { it.readBytes() }

        assertTrue(bytes.contentEquals(payload))
        assertTrue("the stored passphrase is wiped after use", stored.all { it == '\u0000' })
        assertTrue(withReadableArchive(file, typed = " ", stored = { "stored one".toCharArray() }) { it.readBytes() }.contentEquals(payload))
    }

    @Test
    fun `a typed passphrase wins over the stored one`() = runBlocking {
        val file = tempFile("export.zip", payload)
        BackupCipher.encrypt(file, "typed one".toCharArray())

        val bytes = withReadableArchive(file, typed = "typed one", stored = { "stored one".toCharArray() }) { it.readBytes() }

        assertTrue(bytes.contentEquals(payload))
    }

    @Test
    fun `no passphrase anywhere still asks for one`() {
        val file = tempFile("backup.zip", payload)
        BackupCipher.encrypt(file, "right".toCharArray())
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { withReadableArchive(file, typed = null, stored = { null }) { error("not reached") } }
        }
        assertTrue(error.message!!.contains("enter its passphrase"))
    }

    @Test
    fun `a saved passphrase that does not fit asks him to type it, not that his passphrase is wrong`() {
        // He typed nothing: "Wrong passphrase" would blame a passphrase he never entered.
        val file = tempFile("export.zip", payload)
        BackupCipher.encrypt(file, "export one".toCharArray())

        val saved = assertThrows(IllegalStateException::class.java) {
            runBlocking { withReadableArchive(file, typed = null, stored = { "stored one".toCharArray() }) { error("not reached") } }
        }
        assertEquals(STORED_PASSPHRASE_FAILED, saved.message)
        val typed = assertThrows(IllegalStateException::class.java) {
            runBlocking { withReadableArchive(file, typed = "typo", stored = { "stored one".toCharArray() }) { error("not reached") } }
        }
        assertEquals("a typed one that does not fit is still a wrong passphrase", "Wrong passphrase or corrupted archive", typed.message)
        assertEquals("no decrypted temp is left behind", listOf("export.zip"), file.parentFile!!.list()!!.toList())
    }

    // The streaming contract is BackupCipherSegmentsTest (format v2), not a source pin.

    @Test
    fun `a one megabyte archive round-trips byte-identically`() {
        val bytes = ByteArray(1_048_576) { (it * 31 + 7).toByte() }
        val file = tempFile("large.zip", bytes)
        BackupCipher.encrypt(file, "stream".toCharArray())
        val out = tempFile("large-out.zip")
        BackupCipher.decrypt(file, out, "stream".toCharArray())
        assertTrue(out.readBytes().contentEquals(bytes))
    }
}
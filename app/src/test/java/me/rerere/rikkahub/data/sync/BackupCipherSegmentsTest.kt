package me.rerere.rikkahub.data.sync

import java.io.File
import java.io.RandomAccessFile
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The backup cipher fed the whole archive to one AES-GCM operation. Java's provider streams that,
 * but Android's (Conscrypt) holds every byte until doFinal, so on the phone a large backup ran
 * out of memory. Format v2 seals fixed-size segments, each its own GCM operation, with the
 * segment number in the nonce and the header plus an is-last flag as associated data, so a
 * dropped, reordered or cut-off segment is caught.
 */
class BackupCipherSegmentsTest {

    private val segment = 4096
    private val headerBytes = 8 + 4 + 16 + 8 + 4
    private val tagBytes = 16

    private fun tempFile(name: String, bytes: ByteArray? = null): File {
        val dir = createTempDirectory("cipher-v2").toFile()
        return File(dir, name).also { if (bytes != null) it.writeBytes(bytes) }
    }

    private fun encrypted(bytes: ByteArray, pass: String = "pass"): File =
        tempFile("backup.zip", bytes).also { BackupCipher.encrypt(it, pass.toCharArray(), segmentBytes = segment) }

    @Test
    fun `the archive is sealed in segments`() {
        val file = encrypted(ByteArray(10_000) { it.toByte() })
        assertEquals("RKHUBBK3", file.readBytes().copyOfRange(0, 8).toString(Charsets.US_ASCII))
        // R8.7: the iteration count travels in the header (600k; v2 used a fixed 150k).
        assertEquals(600_000, java.nio.ByteBuffer.wrap(file.readBytes().copyOfRange(8, 12)).int)
        // 4096 + 4096 + 1808 plaintext bytes, each segment with its own tag.
        assertEquals((headerBytes + 10_000 + 3 * tagBytes).toLong(), file.length())

        val out = tempFile("out.zip")
        BackupCipher.decrypt(file, out, "pass".toCharArray())
        assertTrue(out.readBytes().contentEquals(ByteArray(10_000) { it.toByte() }))
    }

    @Test
    fun `an empty archive round-trips as one final segment`() {
        val file = encrypted(ByteArray(0))
        assertEquals((headerBytes + tagBytes).toLong(), file.length())
        val out = tempFile("out.zip")
        BackupCipher.decrypt(file, out, "pass".toCharArray())
        assertEquals(0L, out.length())
    }

    @Test
    fun `a file cut at a segment boundary is refused and leaves nothing behind`() {
        val file = encrypted(ByteArray(10_000) { 7 })
        val bytes = file.readBytes()
        file.writeBytes(bytes.copyOfRange(0, headerBytes + 2 * (segment + tagBytes)))
        val out = tempFile("out.zip")
        assertThrows(GeneralSecurityException::class.java) { BackupCipher.decrypt(file, out, "pass".toCharArray()) }
        assertFalse(out.exists())
    }

    @Test
    fun `swapped segments are refused`() {
        val file = encrypted(ByteArray(10_000) { (it % 251).toByte() })
        val bytes = file.readBytes()
        val sealed = segment + tagBytes
        val first = bytes.copyOfRange(headerBytes, headerBytes + sealed)
        val second = bytes.copyOfRange(headerBytes + sealed, headerBytes + 2 * sealed)
        second.copyInto(bytes, headerBytes)
        first.copyInto(bytes, headerBytes + sealed)
        file.writeBytes(bytes)
        assertThrows(GeneralSecurityException::class.java) {
            BackupCipher.decrypt(file, tempFile("out.zip"), "pass".toCharArray())
        }
    }

    @Test
    fun `a backup made by an older version still opens`() {
        val payload = ByteArray(5_000) { (it * 3).toByte() }
        val file = tempFile("old.zip").also { it.writeBytes(v1Envelope(payload, "old pass")) }
        assertTrue(BackupCipher.isEncrypted(file))
        val out = tempFile("out.zip")
        BackupCipher.decrypt(file, out, "old pass".toCharArray())
        assertTrue(out.readBytes().contentEquals(payload))
    }

    @Test
    fun `an older backup too large to open in memory gets a clear error`() {
        val file = tempFile("big-old.zip")
        RandomAccessFile(file, "rw").use { raf ->
            raf.write("RKHUBBK1".toByteArray(Charsets.US_ASCII))
            raf.setLength(4096)
        }
        val error = assertThrows(LegacyBackupTooLargeException::class.java) {
            BackupCipher.decrypt(file, tempFile("out.zip"), "x".toCharArray(), legacyLimitBytes = 1024)
        }
        assertTrue(error.message!!.contains("older version"))
    }

    @Test
    fun `a v2 archive made before the stronger key still opens`() {
        val plain = "settings and chats".toByteArray()
        val file = tempFile("v2.enc").apply { writeBytes(v2Envelope(plain, "pw")) }
        val out = tempFile("v2.zip")
        BackupCipher.decrypt(file, out, "pw".toCharArray())
        assertEquals("settings and chats", out.readBytes().toString(Charsets.UTF_8))
    }

    /** The v2 envelope: magic || salt || noncePrefix || segmentBytes, one final segment, 150k iterations. */
    private fun v2Envelope(plain: ByteArray, pass: String): ByteArray {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val noncePrefix = ByteArray(8).also { SecureRandom().nextBytes(it) }
        val header = "RKHUBBK2".toByteArray(Charsets.US_ASCII) + salt + noncePrefix +
            java.nio.ByteBuffer.allocate(4).putInt(1024).array()
        val key = SecretKeySpec(
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(PBEKeySpec(pass.toCharArray(), salt, 150_000, 256)).encoded,
            "AES",
        )
        val nonce = noncePrefix + java.nio.ByteBuffer.allocate(4).putInt(0).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
            updateAAD(header)
            updateAAD(byteArrayOf(1))
        }
        return header + cipher.doFinal(plain)
    }

    /** The v1 envelope: magic || salt(16) || iv(12) || one AES-256-GCM over the whole archive. */
    private fun v1Envelope(plain: ByteArray, pass: String): ByteArray {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val key = SecretKeySpec(
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(PBEKeySpec(pass.toCharArray(), salt, 150_000, 256)).encoded,
            "AES",
        )
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv)) }
        return "RKHUBBK1".toByteArray(Charsets.US_ASCII) + salt + iv + cipher.doFinal(plain)
    }
}

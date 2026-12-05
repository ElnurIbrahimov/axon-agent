package me.rerere.rikkahub.data.sync

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Passphrase encryption for backup archives (manual export and safe backup).
 *
 * Format v2 (written since 2026-11-07):
 *   header  = "RKHUBBK2" || salt(16) || noncePrefix(8) || segmentBytes(4, big-endian)
 *   segment = AES-256-GCM(plaintext[i]) || tag(16), one GCM operation per segment, where
 *             nonce = noncePrefix || i (4, big-endian) and AAD = header || isLast(1).
 * Every segment except the last holds exactly segmentBytes of plaintext; an empty archive is one
 * empty final segment. A dropped, reordered, duplicated or cut-off segment fails its tag.
 *
 * Why segments: v1 ran the whole archive through one GCM operation. Java's provider streams
 * that, but Android's Conscrypt holds every byte until doFinal, so a large backup ran out of
 * memory on the phone while every JVM test passed. Each segment is its own doFinal, so memory
 * stays at about one segment on any provider.
 *
 * Format v1 ("RKHUBBK1" || salt || iv(12) || one GCM over everything) still opens, but only up
 * to [legacyLimitBytes]: on Android it is held in memory whole.
 *
 * Format v3 ("RKHUBBK3") is v2 with the PBKDF2 iteration count in the header, after the magic
 * (it is part of the AAD): new archives use 600k iterations (OWASP 2023 for PBKDF2-SHA256); v2
 * archives (150k, no count in the header) still open.
 *
 * Key: PBKDF2WithHmacSHA256, 256-bit. Output goes through a sibling temp file
 * and an atomic move, so a failure never leaves a truncated archive or partial plaintext.
 */
object BackupCipher {
    private val MAGIC_V1 = "RKHUBBK1".toByteArray(Charsets.US_ASCII)
    private val MAGIC_V2 = "RKHUBBK2".toByteArray(Charsets.US_ASCII)
    private val MAGIC_V3 = "RKHUBBK3".toByteArray(Charsets.US_ASCII)
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val NONCE_PREFIX_BYTES = 8
    private const val TAG_BITS = 128
    private const val TAG_BYTES = TAG_BITS / 8
    /** v1 and v2 archives: the count was fixed and not stored. */
    private const val LEGACY_ITERATIONS = 150_000

    /** New archives (v3); stored in the header. */
    internal const val ITERATIONS = 600_000

    /** A v3 header outside this range is corrupt (or made to stall the phone). */
    private val ITERATION_RANGE = 100_000..10_000_000
    private const val KEY_BITS = 256
    private const val STREAM_BUFFER_BYTES = 64 * 1024
    internal const val SEGMENT_BYTES = 1024 * 1024
    private const val MAX_SEGMENT_BYTES = 16 * 1024 * 1024

    /** The largest v1 archive that is opened: Conscrypt keeps all of it in memory at once. */
    fun legacyLimitBytes(): Long = minOf(128L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 4)

    /** True when [file] starts with either encrypted-backup magic. */
    fun isEncrypted(file: File): Boolean = runCatching {
        val head = ByteArray(MAGIC_V2.size)
        file.inputStream().use { if (readFully(it, head) != head.size) return false }
        head.contentEquals(MAGIC_V1) || head.contentEquals(MAGIC_V2) || head.contentEquals(MAGIC_V3)
    }.getOrDefault(false)

    /** Encrypts [plain] in place (the file's contents are replaced by the v3 envelope). */
    fun encrypt(plain: File, passphrase: CharArray, segmentBytes: Int = SEGMENT_BYTES) {
        require(segmentBytes in 1..MAX_SEGMENT_BYTES) { "segment size out of range" }
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val noncePrefix = ByteArray(NONCE_PREFIX_BYTES).also { SecureRandom().nextBytes(it) }
        val header = MAGIC_V3 + intBytes(ITERATIONS) + salt + noncePrefix + intBytes(segmentBytes)
        val key = deriveKey(passphrase, salt, ITERATIONS)

        val temp = siblingTemp(plain, "enc")
        try {
            FileOutputStream(temp).use { out ->
                out.write(header)
                plain.inputStream().buffered(STREAM_BUFFER_BYTES).use { input ->
                    // One segment of look-ahead: a segment is last when nothing follows it.
                    var current = readUpTo(input, segmentBytes)
                    var index = 0
                    while (true) {
                        val next = readUpTo(input, segmentBytes)
                        val last = next.isEmpty()
                        out.write(segmentCipher(Cipher.ENCRYPT_MODE, key, noncePrefix, index, header, last).doFinal(current))
                        if (last) break
                        current = next
                        index++
                    }
                }
            }
            Files.move(temp.toPath(), plain.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /**
     * Decrypts [encrypted] into [target]. Throws [GeneralSecurityException] on a wrong passphrase
     * or any corruption, and [LegacyBackupTooLargeException] for a v1 archive over [legacyLimitBytes].
     */
    fun decrypt(
        encrypted: File,
        target: File,
        passphrase: CharArray,
        legacyLimitBytes: Long = legacyLimitBytes(),
    ) {
        val temp = siblingTemp(target, "dec")
        try {
            FileInputStream(encrypted).use { raw ->
                val input = raw.buffered(STREAM_BUFFER_BYTES)
                val magic = ByteArray(MAGIC_V2.size)
                require(readFully(input, magic) == magic.size) { "not a Axon Agent encrypted backup" }
                FileOutputStream(temp).use { out ->
                    when {
                        magic.contentEquals(MAGIC_V3) -> {
                            val iterationBytes = readExactly(input, 4)
                            val iterations = ByteBuffer.wrap(iterationBytes).int
                            require(iterations in ITERATION_RANGE) { "corrupted backup header" }
                            decryptSegments(input, out, passphrase, MAGIC_V3 + iterationBytes, iterations)
                        }
                        magic.contentEquals(MAGIC_V2) -> decryptSegments(input, out, passphrase, MAGIC_V2, LEGACY_ITERATIONS)
                        magic.contentEquals(MAGIC_V1) -> {
                            if (encrypted.length() > legacyLimitBytes) {
                                throw LegacyBackupTooLargeException(
                                    "This backup was made by an older version of the app and is too large " +
                                        "to open on this phone (${encrypted.length() / (1024 * 1024)} MB). " +
                                        "Open it with the version that made it and export it again.",
                                )
                            }
                            decryptV1(input, out, passphrase)
                        }
                        else -> throw IllegalArgumentException("not a Axon Agent encrypted backup")
                    }
                }
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (failure: Throwable) {
            // Never leave a partial plaintext archive (or a half-written target) behind.
            temp.delete()
            throw failure
        }
    }

    /** v2 and v3 bodies; [prefix] is the header up to the salt (magic, and v3's iteration count). */
    private fun decryptSegments(input: InputStream, out: OutputStream, passphrase: CharArray, prefix: ByteArray, iterations: Int) {
        val salt = readExactly(input, SALT_BYTES)
        val noncePrefix = readExactly(input, NONCE_PREFIX_BYTES)
        val sizeBytes = readExactly(input, 4)
        val segmentBytes = ByteBuffer.wrap(sizeBytes).int
        require(segmentBytes in 1..MAX_SEGMENT_BYTES) { "corrupted backup header" }
        val header = prefix + salt + noncePrefix + sizeBytes
        val key = deriveKey(passphrase, salt, iterations)
        val sealedBytes = segmentBytes + TAG_BYTES

        var current = readUpTo(input, sealedBytes)
        var index = 0
        while (true) {
            if (current.size < TAG_BYTES) throw AEADBadTagException("truncated backup")
            val next = readUpTo(input, sealedBytes)
            val last = next.isEmpty()
            out.write(segmentCipher(Cipher.DECRYPT_MODE, key, noncePrefix, index, header, last).doFinal(current))
            if (last) break
            current = next
            index++
        }
    }

    private fun decryptV1(input: InputStream, out: OutputStream, passphrase: CharArray) {
        val salt = readExactly(input, SALT_BYTES)
        val iv = readExactly(input, IV_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, deriveKey(passphrase, salt, LEGACY_ITERATIONS), GCMParameterSpec(TAG_BITS, iv))
        // Manual update()/doFinal(): CipherInputStream can swallow the GCM tag failure into an
        // IOException; doFinal surfaces the real GeneralSecurityException.
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            cipher.update(buffer, 0, read)?.let(out::write)
        }
        cipher.doFinal()?.let(out::write)
    }

    private fun segmentCipher(
        mode: Int,
        key: SecretKeySpec,
        noncePrefix: ByteArray,
        index: Int,
        header: ByteArray,
        last: Boolean,
    ): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, key, GCMParameterSpec(TAG_BITS, noncePrefix + intBytes(index)))
        updateAAD(header)
        updateAAD(byteArrayOf(if (last) 1 else 0))
    }

    private fun intBytes(value: Int): ByteArray = ByteBuffer.allocate(4).putInt(value).array()

    /** Up to [size] bytes; shorter only at the end of the stream, empty when nothing is left. */
    private fun readUpTo(input: InputStream, size: Int): ByteArray {
        val buffer = ByteArray(size)
        val read = readFully(input, buffer)
        return if (read == size) buffer else buffer.copyOf(read)
    }

    private fun readExactly(input: InputStream, size: Int): ByteArray =
        ByteArray(size).also { require(readFully(input, it) == size) { "truncated backup header" } }

    private fun readFully(input: InputStream, buffer: ByteArray): Int {
        var offset = 0
        while (offset < buffer.size) {
            val read = input.read(buffer, offset, buffer.size - offset)
            if (read < 0) break
            offset += read
        }
        return offset
    }

    private fun siblingTemp(target: File, suffix: String): File =
        File(target.absoluteFile.parentFile, "${target.name}.$suffix.tmp")

    private fun deriveKey(passphrase: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(passphrase, salt, iterations, KEY_BITS)
        return try {
            SecretKeySpec(
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded,
                "AES",
            )
        } finally {
            spec.clearPassword()
        }
    }
}

/**
 * A cloud-synced archive is uploaded verbatim.
 *
 * S3Sync and WebDavSync both call createBackup(includeCredentials = ...) and push the resulting ZIP
 * to remote storage without ever passing it through this cipher, so selecting the CREDENTIALS item
 * uploaded every provider API key in cleartext to a bucket or WebDAV share (and the endpoint check
 * only logs when the transport is plain http). The encrypted export path is a different flow the
 * user has to choose explicitly.
 *
 * Until cloud sync has a passphrase-bound encryption path, refuse rather than upload: a silent drop
 * would look like the credentials were backed up, and a warning-only log is invisible to the user.
 */
fun requireEncryptableCloudBackup(includeCredentials: Boolean) {
    if (!includeCredentials) return
    throw IllegalStateException(
        "Cloud sync cannot include credentials: the archive is uploaded unencrypted. " +
            "Use the encrypted manual export for credentials, or turn off the credentials item.",
    )
}

/**
 * The manual export is the one path that may carry credentials, and only encrypted. It used to run
 * [requireEncryptableCloudBackup] as well, so selecting Credentials always threw - and the message
 * pointed the user at the very export that was failing.
 *
 * @return whether the archive should include credentials.
 */
fun requireEncryptedCredentialExport(includeCredentials: Boolean, passphrase: String?): Boolean {
    if (!includeCredentials) return false
    if (passphrase.isNullOrBlank()) {
        throw IllegalStateException(
            "Credentials can only be exported encrypted: enter a passphrase, or turn off the credentials item.",
        )
    }
    return true
}

/** A v1 archive too large to hold in memory, which Android's GCM provider needs to open it. */
class LegacyBackupTooLargeException(message: String) : IllegalStateException(message)

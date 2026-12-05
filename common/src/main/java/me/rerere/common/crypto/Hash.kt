package me.rerere.common.crypto

import java.security.MessageDigest

/**
 * One SHA-256 implementation instead of four copies
 * (`SearchMerge`, `ArtifactRepository`, `KeyRoulette`, `ModelInstall` each had their own).
 *
 * The output is lowercase hex, byte-for-byte the same as those copies produced, so stored
 * digests/cache keys and the model catalog checksums keep matching.
 */
private const val HEX = "0123456789abcdef"

fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val out = StringBuilder(digest.size * 2)
    for (byte in digest) {
        val value = byte.toInt() and 0xFF
        out.append(HEX[value ushr 4]).append(HEX[value and 0x0F])
    }
    return out.toString()
}

fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

package me.rerere.common.crypto

import org.junit.Assert.assertEquals
import org.junit.Test

class HashTest {

    @Test
    fun `sha256 of the abc vector matches the standard`() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sha256Hex("abc"),
        )
    }

    @Test
    fun `string and byte overloads agree and use UTF-8`() {
        // Compare the two overloads on multi-byte input instead of hardcoding a second digest.
        val text = "Привет, 世界 🌍"
        assertEquals(sha256Hex(text.toByteArray(Charsets.UTF_8)), sha256Hex(text))
    }

    @Test
    fun `output is lowercase 64-char hex`() {
        val digest = sha256Hex(ByteArray(0))
        assertEquals(64, digest.length)
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", digest)
        assertEquals(digest, digest.lowercase())
    }
}

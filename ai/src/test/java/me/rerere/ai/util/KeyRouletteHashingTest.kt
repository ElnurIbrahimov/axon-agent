package me.rerere.ai.util

import me.rerere.common.crypto.sha256Hex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 02-F3 - the LRU key cache persists only SHA-256 hashes: this helper is the single
 * definition both stores use, and both the persisted form and the legacy-file migration
 * depend on its exact shape (lowercase 64-hex).
 */
class KeyRouletteHashingTest {

    @Test
    fun `sha256Hex is stable lowercase hex and never the raw key`() {
        val hash = sha256Hex("sk-test-123")
        assertEquals(64, hash.length)
        assertTrue(hash.matches(Regex("^[0-9a-f]{64}$")))
        assertEquals(hash, sha256Hex("sk-test-123"))
        assertFalse(hash.contains("sk-test"))
        // Known-answer: SHA-256 of the empty string.
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            sha256Hex(""),
        )
    }
}

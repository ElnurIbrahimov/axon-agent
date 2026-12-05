package me.rerere.ai.provider.providers.openai

import java.io.ByteArrayInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Test

/**
 * 2026-10-22 ten-lens L02-14 - a provider-supplied image URL is untrusted input: the download
 * must be bounded instead of reading whatever arrives into memory.
 */
class GeneratedImageBoundTest {

    @Test
    fun `bytes under the cap are returned unchanged`() {
        val payload = ByteArray(1000) { (it % 251).toByte() }
        assertArrayEquals(payload, readGeneratedImageBytes(ByteArrayInputStream(payload), 4096))
    }

    @Test
    fun `exactly the cap is allowed`() {
        val payload = ByteArray(4096) { 7 }
        assertArrayEquals(payload, readGeneratedImageBytes(ByteArrayInputStream(payload), 4096))
    }

    @Test
    fun `one byte over the cap fails instead of buffering`() {
        val payload = ByteArray(4097) { 7 }
        val failure = runCatching {
            readGeneratedImageBytes(ByteArrayInputStream(payload), 4096)
        }.exceptionOrNull()
        checkNotNull(failure) { "an oversized image must not be fully read" }
        assert(failure.message.orEmpty().contains("exceeds"))
    }

    @Test
    fun `an empty body is empty, not an error`() {
        assertArrayEquals(ByteArray(0), readGeneratedImageBytes(ByteArrayInputStream(ByteArray(0)), 10))
    }
}

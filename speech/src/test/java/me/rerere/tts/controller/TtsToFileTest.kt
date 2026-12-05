package me.rerere.tts.controller

import me.rerere.tts.model.AudioChunk
import me.rerere.tts.model.AudioFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * X7: text_to_speech can save what it says as an audio file. Raw PCM from a speech engine becomes
 * a playable WAV; an engine's MP3 (or WAV) is kept as it came.
 */
class TtsToFileTest {

    private fun le32(bytes: ByteArray, at: Int) = ByteBuffer.wrap(bytes, at, 4).order(ByteOrder.LITTLE_ENDIAN).int
    private fun le16(bytes: ByteArray, at: Int) = ByteBuffer.wrap(bytes, at, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt()

    @Test
    fun `pcm chunks become one valid wav`() {
        val first = ByteArray(100) { 1 }
        val second = ByteArray(60) { 2 }
        val file = speechFile(
            listOf(
                AudioChunk(first, AudioFormat.PCM, sampleRate = 24_000),
                AudioChunk(second, AudioFormat.PCM, sampleRate = 24_000, isLast = true),
            ),
        )
        val wav = file.bytes
        assertEquals("audio/wav", file.mimeType)
        assertEquals("wav", file.extension)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals(36 + 160, le32(wav, 4))
        assertEquals("WAVE", String(wav, 8, 4))
        assertEquals("fmt ", String(wav, 12, 4))
        assertEquals(1, le16(wav, 20)) // PCM
        assertEquals(1, le16(wav, 22)) // mono
        assertEquals(24_000, le32(wav, 24))
        assertEquals(48_000, le32(wav, 28)) // byte rate
        assertEquals(16, le16(wav, 34)) // bits
        assertEquals("data", String(wav, 36, 4))
        assertEquals(160, le32(wav, 40))
        assertEquals(44 + 160, wav.size)
        assertArrayEquals(first + second, wav.copyOfRange(44, wav.size))
    }

    @Test
    fun `mp3 is passed through as it came`() {
        val a = byteArrayOf(0x49, 0x44, 0x33, 1)
        val b = byteArrayOf(5, 6, 7)
        val file = speechFile(listOf(AudioChunk(a, AudioFormat.MP3), AudioChunk(b, AudioFormat.MP3, isLast = true)))
        assertEquals("audio/mpeg", file.mimeType)
        assertEquals("mp3", file.extension)
        assertArrayEquals(a + b, file.bytes)
    }

    @Test
    fun `nothing spoken or mixed formats are refused`() {
        assertTrue(runCatching { speechFile(emptyList()) }.isFailure)
        assertTrue(runCatching { speechFile(listOf(AudioChunk(byteArrayOf(1), AudioFormat.PCM), AudioChunk(byteArrayOf(2), AudioFormat.MP3))) }.isFailure)
    }
}

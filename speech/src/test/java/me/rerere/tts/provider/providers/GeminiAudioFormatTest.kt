package me.rerere.tts.provider.providers

import me.rerere.tts.model.AudioFormat
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Gemini 3.8 TTS sends a whole WAV file where the older preview models sent bare PCM; the
 * player wraps PCM in its own header, so a WAV body must not be labelled PCM.
 */
class GeminiAudioFormatTest {

    @Test
    fun `a riff wave body is played as wav`() {
        val wav = "RIFF".toByteArray(Charsets.US_ASCII) + byteArrayOf(36, 0, 0, 0) +
            "WAVE".toByteArray(Charsets.US_ASCII) + ByteArray(32)
        assertEquals(AudioFormat.WAV, geminiAudioFormat(wav))
    }

    @Test
    fun `bare pcm stays pcm`() {
        assertEquals(AudioFormat.PCM, geminiAudioFormat(ByteArray(480) { (it % 7).toByte() }))
        assertEquals(AudioFormat.PCM, geminiAudioFormat(ByteArray(4)))
    }
}

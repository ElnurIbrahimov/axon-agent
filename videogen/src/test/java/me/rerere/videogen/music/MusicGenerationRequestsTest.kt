package me.rerere.videogen.music

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicGenerationRequestsTest {

    private fun Request.bodyText(): String = Buffer().also { body!!.writeTo(it) }.readUtf8()

    @Test
    fun `elevenlabs music clamps the length into 3 s to 10 min`() {
        val request = elevenLabsMusicRequest(MusicGenerationProviderSetting.ElevenLabs(" k "), "lofi beat", durationSeconds = 1, instrumental = true)
        assertEquals("https://api.elevenlabs.io/v1/music?output_format=mp3_44100_128", request.url.toString())
        assertEquals("k", request.header("xi-api-key"))
        val body = request.bodyText()
        assertTrue(body, body.contains(""""music_length_ms":3000""") && body.contains(""""force_instrumental":true""") && body.contains(""""model_id":"music_v2_5""""))
        val long = elevenLabsMusicRequest(MusicGenerationProviderSetting.ElevenLabs("k"), "epic", durationSeconds = 3600, instrumental = false).bodyText()
        assertTrue(long, long.contains(""""music_length_ms":600000"""))
        val free = elevenLabsMusicRequest(MusicGenerationProviderSetting.ElevenLabs("k"), "epic", durationSeconds = null, instrumental = false).bodyText()
        assertTrue(free, !free.contains("music_length_ms"))
    }

    @Test
    fun `stable audio posts a form with the length in range and wants audio back`() {
        val request = stableAudioRequest(MusicGenerationProviderSetting.StableAudio("k"), "rain on a roof", durationSeconds = 500, instrumental = false)
        assertEquals("https://api.stability.ai/v2beta/audio/stable-audio-2/text-to-audio", request.url.toString())
        assertEquals("audio/*", request.header("Accept"))
        val body = request.bodyText()
        assertTrue(body, body.contains("190") && body.contains("stable-audio-2.5") && body.contains("mp3"))
    }

    @Test
    fun `lyria goes to the interactions endpoint with its revision header`() {
        val request = lyriaRequest(MusicGenerationProviderSetting.Lyria("k"), "a calm piano piece", durationSeconds = 30, instrumental = true)
        assertEquals("https://generativelanguage.googleapis.com/v1beta/interactions", request.url.toString())
        assertEquals("k", request.header("x-goog-api-key"))
        assertEquals(LYRIA_API_REVISION, request.header("Api-Revision"))
        val body = request.bodyText()
        assertTrue(body, body.contains(""""model":"lyria-3-clip-preview"""") && body.contains("Instrumental only") && body.contains("About 30 seconds"))
    }

    @Test
    fun `lyria audio is the first audio block in the steps`() {
        val reply = Json.parseToJsonElement(
            """{"id":"i1","steps":[{"type":"thinking"},{"type":"model_output","content":[{"type":"text","text":"here"},{"type":"audio","data":"AQID","mime_type":"audio/mp3"}]}]}"""
        ).jsonObject
        val audio = lyriaAudio(reply)!!
        assertArrayEquals(byteArrayOf(1, 2, 3), audio.bytes)
        assertEquals("audio/mp3", audio.mimeType)
        assertNull(lyriaAudio(Json.parseToJsonElement("""{"steps":[{"type":"model_output","content":[{"type":"text","text":"no"}]}]}""").jsonObject))
    }
}

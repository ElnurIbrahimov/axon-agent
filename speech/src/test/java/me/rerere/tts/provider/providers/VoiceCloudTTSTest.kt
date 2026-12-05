package me.rerere.tts.provider.providers

import me.rerere.tts.provider.TTSProviderSetting
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCloudTTSTest {

    private fun Request.bodyText(): String = Buffer().also { body!!.writeTo(it) }.readUtf8()

    @Test
    fun `cartesia posts the transcript with its version header`() {
        val request = cartesiaRequest(TTSProviderSetting.Cartesia(apiKey = " sk_car_x ", voiceId = "v1"), "Hello")
        assertEquals("https://api.cartesia.ai/tts/bytes", request.url.toString())
        assertEquals("Bearer sk_car_x", request.header("Authorization"))
        assertEquals(CARTESIA_VERSION, request.header("Cartesia-Version"))
        val body = request.bodyText()
        assertTrue(body, body.contains(""""model_id":"sonic-3.6""""))
        assertTrue(body, body.contains(""""transcript":"Hello""""))
        assertTrue(body, body.contains(""""voice":{"id":"v1"}"""))
        assertTrue(body, body.contains(""""container":"mp3""""))
        assertFalse(body, body.contains("language"))
    }

    @Test
    fun `deepgram speaks with the voice as the model`() {
        val request = deepgramSpeakRequest(TTSProviderSetting.Deepgram(apiKey = "k"), "Hi")
        assertEquals("/v1/speak", request.url.encodedPath)
        assertEquals("aura-2-thalia-en", request.url.queryParameter("model"))
        assertEquals("mp3", request.url.queryParameter("encoding"))
        assertEquals("Token k", request.header("Authorization"))
        assertEquals("""{"text":"Hi"}""", request.bodyText())
    }

    @Test
    fun `hume names a library voice and passes acting instructions`() {
        val request = humeRequest(TTSProviderSetting.Hume(apiKey = "k", description = "calm, warm"), "Hi")
        assertEquals("https://api.hume.ai/v0/tts/file", request.url.toString())
        assertEquals("k", request.header("X-Hume-Api-Key"))
        val body = request.bodyText()
        assertTrue(body, body.contains(""""voice":{"name":"Ava Song","provider":"HUME_AI"}"""))
        assertTrue(body, body.contains(""""description":"calm, warm""""))
        assertTrue(body, body.contains(""""format":{"type":"mp3"}"""))
        assertFalse(body, body.contains("speed"))
    }

    @Test
    fun `inworld sends the Basic credential and the reply audio is base64`() {
        val request = inworldRequest(TTSProviderSetting.Inworld(apiKey = "abc="), "Hi")
        assertEquals("https://api.inworld.ai/tts/v1/voice", request.url.toString())
        assertEquals("Basic abc=", request.header("Authorization"))
        val body = request.bodyText()
        assertTrue(body, body.contains(""""modelId":"inworld-tts-2""""))
        assertTrue(body, body.contains(""""audioEncoding":"MP3""""))
        assertArrayEquals(byteArrayOf(1, 2, 3), inworldAudio("""{"audioContent":"AQID"}""".toByteArray()))
    }
}

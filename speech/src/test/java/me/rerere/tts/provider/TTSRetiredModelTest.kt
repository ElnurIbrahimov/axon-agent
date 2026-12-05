package me.rerere.tts.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Google shuts the Gemini preview TTS models down on 2026-12-18. A stored provider still
 * naming one would go silent that day, so settings load swaps the exact old id for the
 * replacement Google names.
 */
class TTSRetiredModelTest {

    @Test
    fun `a shut-down gemini tts id moves to its replacement and keeps everything else`() {
        val stored = TTSProviderSetting.Gemini(apiKey = "k", model = "gemini-2.5-flash-preview-tts", voiceName = "Puck")

        val migrated = stored.withRetiredModelReplaced()

        assertEquals(stored.copy(model = "gemini-3.8-flash-tts"), migrated)
    }

    @Test
    fun `the other retired gemini ids move too`() {
        for (old in listOf("gemini-2.5-pro-preview-tts", "gemini-3.1-flash-tts-preview")) {
            val migrated = TTSProviderSetting.Gemini(model = old).withRetiredModelReplaced()
            assertEquals(old, "gemini-3.8-flash-tts", (migrated as TTSProviderSetting.Gemini).model)
        }
    }

    @Test
    fun `ids that are not shut down and other providers are left alone`() {
        val custom = TTSProviderSetting.Gemini(model = "my-proxy-tts")
        assertSame(custom, custom.withRetiredModelReplaced())
        val openAi = TTSProviderSetting.OpenAI(model = "gpt-4o-mini-tts")
        assertSame(openAi, openAi.withRetiredModelReplaced())
        val elevenLabs = TTSProviderSetting.ElevenLabs(model = "eleven_multilingual_v2")
        assertSame(elevenLabs, elevenLabs.withRetiredModelReplaced())
    }

    @Test
    fun `new gemini and elevenlabs providers default to models that speak azerbaijani`() {
        assertEquals("gemini-3.8-flash-tts", TTSProviderSetting.Gemini().model)
        assertEquals("eleven_v3", TTSProviderSetting.ElevenLabs().model)
    }
}

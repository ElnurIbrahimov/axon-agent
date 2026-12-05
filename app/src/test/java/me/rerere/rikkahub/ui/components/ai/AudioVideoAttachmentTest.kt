package me.rerere.rikkahub.ui.components.ai

import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** X9: his Gemini sign-in takes audio and video attachments too (it sends Gemini's own request). */
class AudioVideoAttachmentTest {

    @Test
    fun `gemini by key and by sign-in take audio and video`() {
        assertTrue(acceptsAudioVideo(ProviderSetting.Google()))
        assertTrue(acceptsAudioVideo(ProviderSetting.GeminiOAuth()))
        assertFalse(acceptsAudioVideo(ProviderSetting.OpenAI()))
        assertFalse(acceptsAudioVideo(null))
    }
}

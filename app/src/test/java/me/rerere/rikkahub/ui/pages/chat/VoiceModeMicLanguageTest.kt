package me.rerere.rikkahub.ui.pages.chat

import me.rerere.asr.ASRProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Test

/** Wave 2 (W m6): voice mode listens in his mic language, as the composer's mic does. */
class VoiceModeMicLanguageTest {

    @Test
    fun voiceModeUsesTheMicLanguage() {
        val deepgram = ASRProviderSetting.Deepgram(apiKey = "k")
        val base = Settings()
        val settings = base.copy(
            asrProviders = listOf(deepgram),
            selectedASRProviderId = deepgram.id,
            assistants = base.assistants.map { it.copy(micLanguage = "az") },
        )
        val chatAssistant = settings.assistants.first().id
        assertEquals("az", (voiceModeAsrProvider(settings, chatAssistant) as ASRProviderSetting.Deepgram).language)

        val phone = settings.copy(assistants = settings.assistants.map { it.copy(micLanguage = "") })
        assertEquals("the phone's language keeps the engine's own setting", "", (voiceModeAsrProvider(phone, chatAssistant) as ASRProviderSetting.Deepgram).language)
    }

    /** Wave 4: the chat's own assistant's mic language, not whichever assistant is current. */
    @Test
    fun voiceModeUsesTheChatsAssistant() {
        val deepgram = ASRProviderSetting.Deepgram(apiKey = "k")
        val base = Settings()
        val russian = base.assistants.first().copy(id = kotlin.uuid.Uuid.random(), micLanguage = "ru")
        val settings = base.copy(
            asrProviders = listOf(deepgram),
            selectedASRProviderId = deepgram.id,
            assistants = base.assistants.map { it.copy(micLanguage = "az") } + russian,
        )
        assertEquals("ru", (voiceModeAsrProvider(settings, russian.id) as ASRProviderSetting.Deepgram).language)
        assertEquals("a chat with no known assistant uses the current one", "az", (voiceModeAsrProvider(settings, null) as ASRProviderSetting.Deepgram).language)
    }
}

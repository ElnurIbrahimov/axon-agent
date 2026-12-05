package me.rerere.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.Locale

/** W1: the mic's language switch (en, az, ru or the phone's) reaches the phone's recognizer and the cloud engine. */
class AsrLanguageTest {

    @Test
    fun choicesAreNormalised() {
        assertEquals("az", MicLanguage.normalize(" AZ "))
        assertEquals("ru", MicLanguage.normalize("ru"))
        assertEquals(MicLanguage.PHONE, MicLanguage.normalize("de"))
        assertEquals(MicLanguage.PHONE, MicLanguage.normalize(null))
    }

    @Test
    fun thePhonesRecognizerGetsARegionTag() {
        val english = Locale.forLanguageTag("en-GB")
        assertEquals("en-GB", MicLanguage.onDeviceTag(MicLanguage.PHONE, english))
        // His English phone variant is kept when he picks English.
        assertEquals("en-GB", MicLanguage.onDeviceTag("en", english))
        assertEquals("az-AZ", MicLanguage.onDeviceTag("az", english))
        assertEquals("ru-RU", MicLanguage.onDeviceTag("ru", english))
        assertEquals("en-US", MicLanguage.onDeviceTag("en", Locale.forLanguageTag("ru-RU")))
    }

    @Test
    fun theCloudEngineGetsTheChoice() {
        fun lang(s: ASRProviderSetting): String = when (s) {
            is ASRProviderSetting.OpenAIRealtime -> s.language
            is ASRProviderSetting.DashScope -> s.language
            is ASRProviderSetting.Volcengine -> s.language
            is ASRProviderSetting.MiMo -> s.language
            is ASRProviderSetting.Step -> s.language
            is ASRProviderSetting.Deepgram -> s.language
            is ASRProviderSetting.ElevenLabsScribe -> s.language
            is ASRProviderSetting.Soniox -> s.language
            is ASRProviderSetting.AssemblyAI -> "-"
        }
        // ISO-639-1 engines take az and ru as they are (Whisper family, Deepgram nova-3, Scribe, Soniox).
        listOf(
            ASRProviderSetting.OpenAIRealtime(),
            ASRProviderSetting.Deepgram(),
            ASRProviderSetting.ElevenLabsScribe(),
            ASRProviderSetting.Soniox(),
        ).forEach { s ->
            assertEquals("az", lang(s.withMicLanguage("az")))
            assertEquals("ru", lang(s.withMicLanguage("ru")))
        }
        // Volcengine takes region tags; az is not one of its codes, so its own setting stays.
        val volc = ASRProviderSetting.Volcengine(language = "zh-CN")
        assertEquals("ru-RU", lang(volc.withMicLanguage("ru")))
        assertEquals("en-US", lang(volc.withMicLanguage("en")))
        assertEquals("zh-CN", lang(volc.withMicLanguage("az")))
        // MiMo and Step know auto, zh and en only.
        assertEquals("en", lang(ASRProviderSetting.MiMo().withMicLanguage("en")))
        assertEquals("auto", lang(ASRProviderSetting.Step(language = "zh").withMicLanguage("ru")))
        // DashScope: en and ru; az keeps its own setting.
        assertEquals("ru", lang(ASRProviderSetting.DashScope().withMicLanguage("ru")))
        assertEquals("", lang(ASRProviderSetting.DashScope().withMicLanguage("az")))
        // The phone's language leaves every engine as he set it up.
        val deepgram = ASRProviderSetting.Deepgram(language = "tr")
        assertSame(deepgram, deepgram.withMicLanguage(MicLanguage.PHONE))
        val assembly = ASRProviderSetting.AssemblyAI()
        assertSame(assembly, assembly.withMicLanguage("ru"))
    }
}

package me.rerere.tts.provider.providers

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

/** W2: the system voice follows the text's language, not only the phone's. */
class SystemTtsLanguageTest {

    private val english = Locale.forLanguageTag("en-GB")
    private val all: (Locale) -> Boolean = { true }

    @Test
    fun ttsLanguageByScript() {
        assertEquals("ru-RU", ttsLocaleFor("Привет, как дела?", english, all).toLanguageTag())
        assertEquals("az-AZ", ttsLocaleFor("Salam, necəsən? Bu gün hava yaxşıdır.", english, all).toLanguageTag())
        assertEquals("az-AZ", ttsLocaleFor("Dağ çox uzaqdır", english, all).toLanguageTag())
        assertEquals("en-GB", ttsLocaleFor("Hello there, how are you?", english, all).toLanguageTag())
        // A Russian word in an English sentence is still English.
        assertEquals("en-GB", ttsLocaleFor("The word for hello is привет.", english, all).toLanguageTag())
        // His Russian phone keeps its own Russian variant for Cyrillic.
        val russian = Locale.forLanguageTag("ru-KZ")
        assertEquals("ru-KZ", ttsLocaleFor("Добрый день", russian, all).toLanguageTag())
    }

    /**
     * Wave 2 (W m5, ruling: az only when at least 15% of the Latin-script words carry ə, ğ or ı): one
     * Azerbaijani place name in an English sentence no longer reads the whole sentence in Azerbaijani.
     */
    @Test
    fun oneAzerbaijaniWordInEnglishStaysEnglish() {
        assertEquals("en-GB", ttsLocaleFor("The weather in Bakı is sunny and warm today", english, all).toLanguageTag())
        assertEquals("en-GB", ttsLocaleFor("I met Ağa at the station after the long meeting", english, all).toLanguageTag())
        // Five of ten words carry the letters: Azerbaijani.
        assertEquals("az-AZ", ttsLocaleFor("Bu gün mən Bakıda idim, sonra evə getdim və yatdım", english, all).toLanguageTag())
    }

    @Test
    fun aMissingVoiceFallsBackToThePhones() {
        val noAz: (Locale) -> Boolean = { it.language != "az" }
        assertEquals("en-GB", ttsLocaleFor("Salam, necəsən?", english, noAz).toLanguageTag())
        val noRu: (Locale) -> Boolean = { it.language != "ru" }
        assertEquals("en-GB", ttsLocaleFor("Привет", english, noRu).toLanguageTag())
    }
}

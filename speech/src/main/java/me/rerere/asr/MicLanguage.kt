package me.rerere.asr

import java.util.Locale

/**
 * The mic's language switch: English, Azerbaijani, Russian, or the phone's own language ([PHONE]).
 * The choice goes to the phone's recognizer as a region tag ([onDeviceTag]) and to the cloud
 * engine's language field ([withMicLanguage]).
 */
object MicLanguage {
    /** The phone's language: every engine keeps its own setting. */
    const val PHONE = ""

    val CHOICES = listOf("en", "az", "ru")

    private val REGION_TAGS = mapOf("en" to "en-US", "az" to "az-AZ", "ru" to "ru-RU")

    fun normalize(code: String?): String = code?.trim()?.lowercase()?.takeIf { it in CHOICES } ?: PHONE

    /** The phone recognizer's EXTRA_LANGUAGE: his phone's own variant when it is the same language. */
    fun onDeviceTag(choice: String, phone: Locale = Locale.getDefault()): String {
        val code = normalize(choice)
        if (code == PHONE || phone.language == code) return phone.toLanguageTag()
        return REGION_TAGS.getValue(code)
    }
}

/**
 * This engine with the mic's language. Engines that take ISO-639-1 codes and list Azerbaijani and
 * Russian get the code as it is (OpenAI's Whisper family, Deepgram nova-3, ElevenLabs Scribe,
 * Soniox). The others get what they know, and keep their own setting otherwise: Volcengine takes
 * region tags (en-US, ru-RU), DashScope en and ru, MiMo and Step only auto, zh and en.
 */
fun ASRProviderSetting.withMicLanguage(choice: String): ASRProviderSetting {
    val code = MicLanguage.normalize(choice)
    if (code == MicLanguage.PHONE) return this
    return when (this) {
        is ASRProviderSetting.OpenAIRealtime -> copy(language = code)
        is ASRProviderSetting.Deepgram -> copy(language = code)
        is ASRProviderSetting.ElevenLabsScribe -> copy(language = code)
        is ASRProviderSetting.Soniox -> copy(language = code)
        is ASRProviderSetting.DashScope -> if (code == "az") this else copy(language = code)
        is ASRProviderSetting.Volcengine -> when (code) {
            "en" -> copy(language = "en-US")
            "ru" -> copy(language = "ru-RU")
            else -> this
        }
        is ASRProviderSetting.MiMo -> copy(language = if (code == "en") "en" else "auto")
        is ASRProviderSetting.Step -> copy(language = if (code == "en") "en" else "auto")
        is ASRProviderSetting.AssemblyAI -> this
    }
}

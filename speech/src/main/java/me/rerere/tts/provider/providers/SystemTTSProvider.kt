package me.rerere.tts.provider.providers

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import me.rerere.common.android.appTempFolder
import me.rerere.tts.model.AudioChunk
import me.rerere.tts.model.TTSRequest
import me.rerere.tts.provider.TTSProvider
import me.rerere.tts.provider.TTSProviderSetting
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellableContinuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val TAG = "SystemTTSProvider"

private val RUSSIAN = Locale.forLanguageTag("ru-RU")
private val AZERBAIJANI = Locale.forLanguageTag("az-AZ")

/** Letters only Azerbaijani's Latin alphabet has among his three languages: ə, ğ and dotless ı. */
private const val AZ_LETTERS = "əƏğĞı"

/** The share of Latin-script words that must carry ə, ğ or ı for the text to read as Azerbaijani. */
private const val AZ_WORD_SHARE = 0.15

/**
 * The voice for [text], by its script: mostly Cyrillic → Russian; Latin where at least
 * [AZ_WORD_SHARE] of the words carry ə, ğ or ı → Azerbaijani (one place name such as "Bakı" in an
 * English sentence stays English); otherwise the phone's language. A language the phone has no
 * voice for ([hasVoice]) falls back to the phone's too, and the phone's own variant is kept when it
 * is the same language.
 */
internal fun ttsLocaleFor(text: String, phone: Locale, hasVoice: (Locale) -> Boolean): Locale {
    var cyrillic = 0
    var other = 0
    for (c in text) {
        if (!c.isLetter()) continue
        if (Character.UnicodeScript.of(c.code) == Character.UnicodeScript.CYRILLIC) cyrillic++ else other++
    }
    val candidate = when {
        cyrillic > other -> RUSSIAN
        azWordShare(text) >= AZ_WORD_SHARE -> AZERBAIJANI
        else -> return phone
    }
    if (phone.language == candidate.language) return phone
    return if (hasVoice(candidate)) candidate else phone
}

/** Of the words written in Latin letters, the share that carry one of [AZ_LETTERS]; 0 with none. */
private fun azWordShare(text: String): Double {
    val words = text.split(WORD_BREAK).filter { word ->
        word.any { it.isLetter() && Character.UnicodeScript.of(it.code) == Character.UnicodeScript.LATIN }
    }
    if (words.isEmpty()) return 0.0
    return words.count { word -> word.any { it in AZ_LETTERS } }.toDouble() / words.size
}

private val WORD_BREAK = Regex("[^\\p{L}]+")

class SystemTTSProvider : TTSProvider<TTSProviderSetting.SystemTTS> {

    /**
     * Engine cached per provider: spinning up TextToSpeech costs
     * ~100 ms per call, and the engine is stateless across utterances (the progress
     * listener is rebound per call). A failed initialization or synthesis clears the
     * cache so the next call retries from scratch.
     */
    @Volatile
    private var engine: TextToSpeech? = null

    @Volatile
    private var engineReady = false

    override fun generateSpeech(
        context: Context,
        providerSetting: TTSProviderSetting.SystemTTS,
        request: TTSRequest
    ): Flow<AudioChunk> = flow {
        val audioData = suspendCancellableCoroutine<ByteArray> { continuation ->
            val cached = engine
            if (cached != null && engineReady) {
                // Reuse path: the engine already initialized once; rebind the listener
                // for this utterance and synthesize directly.
                try {
                    configureAndSynthesize(cached, continuation, context, providerSetting, request)
                } catch (e: Exception) {
                    engine = null
                    engineReady = false
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
                return@suspendCancellableCoroutine
            }
            var tts: TextToSpeech? = null
            val listener = TextToSpeech.OnInitListener { status ->
                if (status == TextToSpeech.SUCCESS) {
                    engineReady = true
                    val ttsInstance = tts
                    if (ttsInstance == null) {
                        if (continuation.isActive) continuation.resumeWithException(
                            Exception("TextToSpeech instance is null")
                        )
                        return@OnInitListener
                    }
                    try {
                        configureAndSynthesize(ttsInstance, continuation, context, providerSetting, request)
                    } catch (e: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                } else {
                    // The init-failure branch used to leak the
                    // engine (shutdown existed only for a failure AFTER a successful
                    // init). Clear the cache and shut the dead instance down.
                    engine = null
                    engineReady = false
                    tts?.shutdown()
                    if (continuation.isActive) continuation.resumeWithException(
                        Exception("Failed to initialize TextToSpeech engine")
                    )
                }
            }
            tts = TextToSpeech(context, listener).also { engine = it }
        }
        emit(
            AudioChunk(
                data = audioData,
                format = me.rerere.tts.model.AudioFormat.WAV,
                isLast = true,
                metadata = mapOf(
                    "provider" to "system",
                    "speechRate" to providerSetting.speechRate.toString(),
                    "pitch" to providerSetting.pitch.toString()
                )
            )
        )
    }

    private fun configureAndSynthesize(
        ttsInstance: TextToSpeech,
        continuation: CancellableContinuation<ByteArray>,
        context: Context,
        providerSetting: TTSProviderSetting.SystemTTS,
        request: TTSRequest,
    ) {
        // The text's own language: Russian or Azerbaijani read on an English phone used to come out
        // in the English voice (or not at all).
        val locale = ttsLocaleFor(request.text, Locale.getDefault()) { candidate ->
            ttsInstance.isLanguageAvailable(candidate) >= TextToSpeech.LANG_AVAILABLE
        }
        val langResult = ttsInstance.setLanguage(locale)

        if (langResult == TextToSpeech.LANG_MISSING_DATA ||
            langResult == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            Log.w(TAG, "generateSpeech: Language $locale not supported")
        }

        // Set speech parameters
        ttsInstance.setSpeechRate(providerSetting.speechRate)
        ttsInstance.setPitch(providerSetting.pitch)

        // Create temporary file for audio output using temp directory like RikkaHubApp
        val tempDir = context.appTempFolder
        val audioFile = File(tempDir, "tts_${System.currentTimeMillis()}.wav")

        val utteranceId = UUID.randomUUID().toString()

        ttsInstance.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                Log.i(TAG, "onStart: TTS engine started!")
            }

            override fun onDone(utteranceId: String?) {
                try {
                    if (audioFile.exists()) {
                        val audioData = audioFile.readBytes()
                        audioFile.delete()

                        if (continuation.isActive) continuation.resume(audioData)
                    } else {
                        if (continuation.isActive) continuation.resumeWithException(
                            Exception("Failed to generate audio file")
                        )
                    }
                } catch (e: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
                // The engine is REUSED across calls now; no shutdown
                // here (shutting down per utterance defeated the cache).
            }

            @Deprecated("UtteranceProgressListener.onError(String) was deprecated in API 21 in favor of onError(String, Int); kept for back-compat")
            override fun onError(utteranceId: String?) {
                Log.e(TAG, "onError: TTS synthesis failed!")
                audioFile.delete()
                if (continuation.isActive) continuation.resumeWithException(
                    Exception("TTS synthesis failed")
                )
            }
        })

        val result = ttsInstance.synthesizeToFile(
            request.text,
            null,
            audioFile,
            utteranceId
        )

        if (result != TextToSpeech.SUCCESS) {
            if (continuation.isActive) continuation.resumeWithException(
                Exception("Failed to start TTS synthesis")
            )
        }
    }
}

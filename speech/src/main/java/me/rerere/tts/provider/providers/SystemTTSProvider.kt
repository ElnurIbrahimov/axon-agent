package me.rerere.tts.provider.providers

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.common.android.appTempFolder
import me.rerere.tts.model.AudioChunk
import me.rerere.tts.model.TTSRequest
import me.rerere.tts.provider.TTSProvider
import me.rerere.tts.provider.TTSProviderSetting
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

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

/** How long the phone's voice engine may take to start. */
private const val ENGINE_START_MS = 10_000L

/** How long one piece may take, the pieces before it in the engine's queue included. */
private const val PIECE_MS = 45_000L

/** A text far longer than a read-aloud piece (text_to_speech saving a whole text) gets more time. */
private const val PIECE_MS_PER_CHAR = 40L

/** What the System voice needs of Android's [TextToSpeech]; a test stands in its own. */
internal interface SpeechEngine {
    fun hasVoice(locale: Locale): Boolean

    /** False when the engine has no voice for [locale]. */
    fun setLanguage(locale: Locale): Boolean
    fun setSpeechRate(rate: Float)
    fun setPitch(pitch: Float)

    /** Queues [text] as utterance [id], spoken into [file]; false when the engine did not take it. */
    fun synthesizeToFile(text: String, file: File, id: String): Boolean
    fun shutdown()
}

/** Starts an engine whose finished and failed utterances go to the waiters; the last argument hears once whether it came up. */
internal typealias SpeechEngineOpener = (Context, UtteranceWaiters, (Boolean) -> Unit) -> SpeechEngine

private class AndroidSpeechEngine(
    context: Context,
    waiters: UtteranceWaiters,
    onReady: (Boolean) -> Unit,
) : SpeechEngine {
    // The listener may be called before the constructor returns (no engine on the phone).
    private val tts = TextToSpeech(context) { status -> onReady(status == TextToSpeech.SUCCESS) }

    init {
        // Once, for the engine's whole life: each request used to replace it with its own, so the
        // answers of the others went to the wrong request or to nobody.
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) = waiters.finished(utteranceId)

            @Deprecated("UtteranceProgressListener.onError(String) was deprecated in API 21 in favor of onError(String, Int); kept for back-compat")
            override fun onError(utteranceId: String?) = waiters.failed(utteranceId, TextToSpeech.ERROR)

            override fun onError(utteranceId: String?, errorCode: Int) = waiters.failed(utteranceId, errorCode)

            override fun onStop(utteranceId: String?, interrupted: Boolean) = waiters.failed(utteranceId, TextToSpeech.STOPPED)
        })
    }

    override fun hasVoice(locale: Locale): Boolean = tts.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE

    override fun setLanguage(locale: Locale): Boolean = tts.setLanguage(locale) >= TextToSpeech.LANG_AVAILABLE

    override fun setSpeechRate(rate: Float) {
        tts.setSpeechRate(rate)
    }

    override fun setPitch(pitch: Float) {
        tts.setPitch(pitch)
    }

    override fun synthesizeToFile(text: String, file: File, id: String): Boolean =
        tts.synthesizeToFile(text, null, file, id) == TextToSpeech.SUCCESS

    override fun shutdown() = tts.shutdown()
}

class SystemTTSProvider internal constructor(
    private val openEngine: SpeechEngineOpener,
    private val engineStartMs: Long = ENGINE_START_MS,
    private val pieceMs: Long = PIECE_MS,
) : TTSProvider<TTSProviderSetting.SystemTTS> {

    constructor() : this(::AndroidSpeechEngine)

    /** An engine that came up, with the requests waiting for it. */
    private class Voice(val engine: SpeechEngine, val waiters: UtteranceWaiters)

    /** Kept across requests: starting an engine costs ~100 ms. Replaced when it stops answering. */
    private val current = AtomicReference<Voice?>(null)

    /** One engine is started at a time: the player asks for three pieces at once. */
    private val starting = Mutex()

    override fun generateSpeech(
        context: Context,
        providerSetting: TTSProviderSetting.SystemTTS,
        request: TTSRequest
    ): Flow<AudioChunk> = flow {
        emit(
            AudioChunk(
                data = synthesize(context, providerSetting, request.text),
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

    private suspend fun synthesize(context: Context, setting: TTSProviderSetting.SystemTTS, text: String): ByteArray {
        // Android refuses such a text the way a dead engine refuses everything, and the engine would be
        // restarted under the pieces it still works on.
        val limit = TextToSpeech.getMaxSpeechInputLength()
        if (text.length >= limit) {
            throw IOException("This text is too long for the phone's voice: ${text.length} characters, and it takes less than $limit at a time")
        }
        val voice = readyVoice(context)
        val id = UUID.randomUUID().toString()
        val file = File(context.appTempFolder, "tts_$id.wav")
        try {
            voice.waiters.await(id, maxOf(pieceMs, text.length * PIECE_MS_PER_CHAR)) { voice.engine.speakInto(file, id, setting, text) }
            val audio = withContext(Dispatchers.IO) { file.readBytes() }
            if (audio.isEmpty()) throw IOException("The phone's voice engine gave no audio")
            return audio
        } catch (e: VoiceEngineStuckException) {
            discard(voice)
            throw e
        } finally {
            file.delete()
        }
    }

    /**
     * Language, speed, pitch and the text go to the engine as one step: they are the engine's own
     * settings, so another request's would otherwise land in between.
     */
    private fun SpeechEngine.speakInto(file: File, id: String, setting: TTSProviderSetting.SystemTTS, text: String): Boolean = synchronized(this) {
        // The text's own language: Russian or Azerbaijani read on an English phone used to come out
        // in the English voice (or not at all).
        val locale = ttsLocaleFor(text, Locale.getDefault(), this::hasVoice)
        if (!setLanguage(locale)) Log.w(TAG, "generateSpeech: Language $locale not supported")
        setSpeechRate(setting.speechRate)
        setPitch(setting.pitch)
        synthesizeToFile(text, file, id)
    }

    private suspend fun readyVoice(context: Context): Voice =
        current.get() ?: starting.withLock { current.get() ?: startVoice(context).also(current::set) }

    /** A new engine that has come up; one that fails, stays quiet or is no longer wanted is shut down. */
    private suspend fun startVoice(context: Context): Voice {
        val ready = CompletableDeferred<Boolean>()
        val waiters = UtteranceWaiters()
        val engine = openEngine(context.applicationContext, waiters) { ready.complete(it) }
        var up = false
        try {
            up = withTimeoutOrNull(engineStartMs) { ready.await() } ?: throw IOException("The phone's voice engine did not answer")
            if (!up) throw IOException("The phone's voice engine did not start")
            return Voice(engine, waiters)
        } finally {
            if (!up) engine.shutdown()
        }
    }

    /** [voice] stopped answering: the next request starts a new engine, and those still waiting for this one hear so. */
    private fun discard(voice: Voice) {
        if (!current.compareAndSet(voice, null)) return
        Log.w(TAG, "the voice engine stopped answering; starting a new one for the next piece")
        voice.waiters.abandon()
        voice.engine.shutdown()
    }
}

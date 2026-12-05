package me.rerere.rikkahub.data.ai.transcribe

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.AV_INLINE_MAX_BYTES
import me.rerere.ai.util.splitApiKeys
import me.rerere.common.http.await
import me.rerere.rikkahub.data.usage.generateBackgroundText
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.io.IOException
import java.util.UUID

private const val TAG = "CloudTranscriber"

/**
 * OpenAI's file transcription (developers.openai.com › API reference › Audio › Create
 * transcription): multipart `file` + `model`, files up to 25 MB, `gpt-transcribe` takes language
 * hints as `languages[]`.
 */
internal const val OPENAI_TRANSCRIBE_URL = "https://api.openai.com/v1/audio/transcriptions"

/** Groq's OpenAI-compatible endpoint (console.groq.com/docs/speech-to-text): `language` is ISO-639-1. */
internal const val GROQ_TRANSCRIBE_URL = "https://api.groq.com/openai/v1/audio/transcriptions"

/** Both endpoints take a file of up to 25 MB (OpenAI's guide; Groq's free tier). */
internal const val ENDPOINT_MAX_BYTES = 25L * 1024 * 1024

/** The file types both endpoints list, with the type each part is sent as. */
private val ENDPOINT_TYPES = mapOf(
    "flac" to "audio/flac", "mp3" to "audio/mpeg", "mp4" to "audio/mp4", "mpeg" to "audio/mpeg",
    "mpga" to "audio/mpeg", "m4a" to "audio/mp4", "ogg" to "audio/ogg", "wav" to "audio/wav", "webm" to "audio/webm",
)

/** Ogg Opus under another name (a Telegram voice note is .oga) goes as .ogg, a name both endpoints know. */
private val OGG_ALIASES = setOf("oga", "opus")

/** Files Gemini gets as video (a Telegram video note): the transcription prompt works the same. */
private val VIDEO_EXTENSIONS = setOf("mp4", "m4v", "mov", "3gp")

/** Model ids on a Gemini provider that don't take audio in for a text answer. */
private val NOT_FOR_LISTENING = listOf("tts", "image", "embedding", "live", "native-audio", "veo", "imagen", "lyria")

/** A chat model that hears audio: a Gemini chat model, not one of [NOT_FOR_LISTENING] (Gemma, image, TTS…). */
internal fun geminiListens(model: me.rerere.ai.provider.Model): Boolean {
    val id = model.modelId.lowercase()
    return model.type == ModelType.CHAT && "gemini" in id && NOT_FOR_LISTENING.none { it in id }
}

/** How long one cloud transcription request may take (one piece of a long recording). */
internal const val ENDPOINT_TIMEOUT_MS = 5L * 60 * 1000
private const val GEMINI_TIMEOUT_MS = 5L * 60 * 1000

private const val GEMINI_PROMPT =
    "Transcribe the speech in this recording word for word, in the language it is spoken in. " +
        "Reply with the transcript only: no title, no timestamps, no comments. If nobody speaks, reply [no speech]."

/** Where a transcription goes. [label] names it in the result; a key is never part of it. */
sealed interface TranscribeEngine {
    val label: String

    /** An OpenAI-compatible /audio/transcriptions endpoint on a documented host. */
    class Endpoint internal constructor(
        val url: String,
        internal val apiKey: String,
        val model: String,
        val vendor: String,
    ) : TranscribeEngine {
        override val label: String get() = "$vendor $model"

        /** gpt-transcribe takes `languages[]` in place of `language` (OpenAI's speech-to-text guide). */
        val languagesField: Boolean get() = model == "gpt-transcribe"

        override fun toString(): String = "Endpoint($url, $model)"
    }

    /** A Gemini chat model hearing the audio as a part of its prompt. */
    class Gemini(val provider: ProviderSetting, val model: Model) : TranscribeEngine {
        override val label: String get() = "Gemini ${model.modelId}"

        override fun toString(): String = "Gemini(${model.modelId})"
    }
}

sealed interface TranscribeOutcome {
    data class Text(val text: String, val engine: String, val pieces: Int = 1) : TranscribeOutcome
    data class Failed(val code: String, val detail: String) : TranscribeOutcome
    data object NoService : TranscribeOutcome
}

/** What the tool and the bot say when he has none of the services. */
const val NO_TRANSCRIPTION_SERVICE =
    "No transcription service: add an OpenAI or Groq provider with a key (their /audio/transcriptions), " +
        "or a Gemini provider (a Google API key or the Gemini sign-in) in Settings › Providers."

/**
 * The service a recording goes to: the first OpenAI or Groq provider with a key (in his provider
 * order), else the first Gemini provider with a model that can listen. Only the documented hosts
 * count, so his key never goes to a host that merely copies OpenAI's chat API.
 */
fun pickTranscribeEngine(providers: List<ProviderSetting>, geminiSignedIn: Boolean = false): TranscribeEngine? {
    val enabled = providers.filter { it.enabled }
    enabled.filterIsInstance<ProviderSetting.OpenAI>().firstNotNullOfOrNull(::endpointFor)?.let { return it }
    return enabled.firstNotNullOfOrNull { geminiFor(it, geminiSignedIn) }
}

/** Whether the Gemini sign-in has an account (GeminiAccountRepository); false when none is set up. */
internal fun geminiAccountSignedIn(): Boolean = try {
    org.koin.core.context.GlobalContext.getOrNull()
        ?.getOrNull<me.rerere.rikkahub.data.gemini.GeminiAccountRepository>()
        ?.accounts?.value?.isNotEmpty() == true
} catch (e: IllegalStateException) {
    android.util.Log.w("CloudTranscriber", "Gemini accounts unreadable; counted as signed out", e)
    false
}

private fun endpointFor(provider: ProviderSetting.OpenAI): TranscribeEngine.Endpoint? {
    val key = splitApiKeys(provider.apiKey).firstOrNull()?.takeIf { it.isNotBlank() } ?: return null
    return when (provider.baseUrl.trim().toHttpUrlOrNull()?.host) {
        "api.openai.com" -> TranscribeEngine.Endpoint(OPENAI_TRANSCRIBE_URL, key, "gpt-transcribe", "OpenAI")
        "api.groq.com" -> TranscribeEngine.Endpoint(GROQ_TRANSCRIBE_URL, key, "whisper-large-v3-turbo", "Groq")
        else -> null
    }
}

private fun geminiFor(provider: ProviderSetting, geminiSignedIn: Boolean): TranscribeEngine.Gemini? {
    val signedIn = when (provider) {
        is ProviderSetting.Google -> provider.apiKey.isNotBlank() || (provider.vertexAI && provider.useServiceAccount)
        // Enabled is not signed in: the account repository has to have an account.
        is ProviderSetting.GeminiOAuth -> geminiSignedIn
        else -> false
    }
    if (!signedIn) return null
    val listeners = provider.models.filter(::geminiListens)
    val model = listeners.firstOrNull { "flash" in it.modelId.lowercase() } ?: listeners.firstOrNull() ?: return null
    return TranscribeEngine.Gemini(provider, model)
}

/** The language hint as an ISO-639-1 code ("az" from "az-AZ"); null when there is none. */
private fun isoLanguage(language: String?): String? =
    language?.trim()?.lowercase()?.substringBefore('-')?.substringBefore('_')?.takeIf { it.length == 2 && it.all(Char::isLetter) }

/** The multipart request for [engine], as both vendors document it. */
fun transcriptionRequest(engine: TranscribeEngine.Endpoint, file: File, language: String?): Request {
    val ext = file.extension.lowercase().let { if (it in OGG_ALIASES) "ogg" else it }
    val body = MultipartBody.Builder()
        .setType(MultipartBody.FORM)
        .addFormDataPart("file", "${file.nameWithoutExtension}.$ext", file.asRequestBody(ENDPOINT_TYPES[ext]?.toMediaType()))
        .addFormDataPart("model", engine.model)
        .apply {
            isoLanguage(language)?.let { code -> addFormDataPart(if (engine.languagesField) "languages[]" else "language", code) }
        }
        .build()
    return Request.Builder()
        .url(engine.url)
        .header("Authorization", "Bearer ${engine.apiKey}")
        .post(body)
        .build()
}

/** The prompt that has a Gemini model write down what it hears in [file]. */
fun geminiTranscribeMessages(file: File, language: String?): List<UIMessage> {
    val hint = isoLanguage(language)?.let { " The speaker most likely uses the language with code '$it'." }.orEmpty()
    val url = "file://${file.absolutePath}"
    val media = if (file.extension.lowercase() in VIDEO_EXTENSIONS) UIMessagePart.Video(url) else UIMessagePart.Audio(url)
    return listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(GEMINI_PROMPT + hint), media)))
}

/** Anything key-like in a vendor's words is cut out before it reaches a result or a log. */
private val KEY_LIKE = Regex("""(sk-|gsk_|AIza)[A-Za-z0-9_\-*.]{4,}|(key|token)=[^&\s"]+""")

internal fun withoutKeys(text: String): String = KEY_LIKE.replace(text, "[key]")

/**
 * Transcribes a recording with a service he already has ([pickTranscribeEngine]): an
 * OpenAI-compatible endpoint, else a Gemini model hearing the audio. The audio leaves the phone for
 * that service only. A long recording goes in pieces of at most ten minutes ([splitter]), each well
 * under the size caps, and the texts are joined in order.
 */
class CloudTranscriber(
    private val context: Context,
    private val providers: () -> List<ProviderSetting>,
    private val http: OkHttpClient,
    private val providerManager: ProviderManager,
    private val splitter: AudioSplitter = MediaAudioSplitter,
    private val geminiSignedIn: () -> Boolean = ::geminiAccountSignedIn,
) {
    /** The service it would use now, or null when he has none. */
    fun engine(): TranscribeEngine? = pickTranscribeEngine(providers(), geminiSignedIn())

    suspend fun transcribe(file: File, language: String?, conversationId: String? = null): TranscribeOutcome {
        val engine = engine() ?: return TranscribeOutcome.NoService
        return withContext(Dispatchers.IO) {
            val pieceDir = File(context.cacheDir, "transcribe/${UUID.randomUUID()}")
            try {
                // A file that can't be cut here goes whole; the service's own size cap still applies.
                val pieces = splitter.split(file, pieceDir)?.takeIf { it.isNotEmpty() } ?: listOf(file)
                val texts = mutableListOf<String>()
                for ((index, piece) in pieces.withIndex()) {
                    val outcome = when (engine) {
                        is TranscribeEngine.Endpoint -> viaEndpoint(engine, piece, language)
                        is TranscribeEngine.Gemini -> viaGemini(engine, piece, language, conversationId)
                    }
                    when (outcome) {
                        is TranscribeOutcome.Text -> texts += outcome.text
                        // A silent stretch of a long recording is not a failure of the whole.
                        is TranscribeOutcome.Failed -> if (outcome.code != "empty_transcript" || pieces.size == 1) {
                            return@withContext if (pieces.size == 1) outcome
                            else outcome.copy(detail = "Piece ${index + 1} of ${pieces.size}: ${outcome.detail}")
                        }
                        TranscribeOutcome.NoService -> return@withContext outcome
                    }
                }
                if (texts.isEmpty()) TranscribeOutcome.Failed("empty_transcript", "No speech was heard in ${file.name}.")
                else TranscribeOutcome.Text(texts.joinToString("\n"), engine.label, pieces.size)
            } finally {
                pieceDir.deleteRecursively()
            }
        }
    }

    private suspend fun viaEndpoint(engine: TranscribeEngine.Endpoint, file: File, language: String?): TranscribeOutcome {
        val ext = file.extension.lowercase().let { if (it in OGG_ALIASES) "ogg" else it }
        if (ext !in ENDPOINT_TYPES) {
            return TranscribeOutcome.Failed("unsupported_format", "${engine.vendor} takes flac, mp3, mp4, mpeg, mpga, m4a, ogg, wav or webm; this file is .${file.extension}.")
        }
        if (file.length() > ENDPOINT_MAX_BYTES) {
            return TranscribeOutcome.Failed("too_large", "${file.name} is ${file.length() / (1024 * 1024)} MB; ${engine.vendor} takes files up to 25 MB.")
        }
        val response = try {
            withTimeoutOrNull(ENDPOINT_TIMEOUT_MS) { http.newCall(transcriptionRequest(engine, file, language)).await() }
        } catch (e: IOException) {
            Log.w(TAG, "transcription request to ${engine.vendor} failed", e)
            return TranscribeOutcome.Failed("network_error", "${engine.vendor} could not be reached: ${withoutKeys(e.message ?: e.javaClass.simpleName)}")
        } ?: return TranscribeOutcome.Failed("timeout", "${engine.vendor} did not answer within 5 minutes.")
        val raw = try {
            response.use { it.body?.string().orEmpty() }
        } catch (e: IOException) {
            Log.w(TAG, "reading ${engine.vendor}'s answer failed", e)
            return TranscribeOutcome.Failed("network_error", "${engine.vendor}'s answer was cut off: ${withoutKeys(e.message ?: e.javaClass.simpleName)}")
        }
        if (response.code == 401 || response.code == 403) {
            return TranscribeOutcome.Failed("key_refused", "${engine.vendor} refused the key (HTTP ${response.code}). Check it in Settings › Providers.")
        }
        val json = try {
            Json.parseToJsonElement(raw) as? JsonObject
        } catch (notJson: IllegalArgumentException) {
            Log.w(TAG, "${engine.vendor} answered with something that isn't JSON", notJson)
            null
        }
        if (!response.isSuccessful) {
            val message = (json?.get("error") as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull ?: raw
            return TranscribeOutcome.Failed("transcription_failed", "${engine.vendor} answered HTTP ${response.code}: ${withoutKeys(message).take(300)}")
        }
        val text = json?.get("text")?.jsonPrimitive?.contentOrNull?.trim()
            ?: return TranscribeOutcome.Failed("transcription_failed", "${engine.vendor} sent no transcript.")
        if (text.isEmpty()) return TranscribeOutcome.Failed("empty_transcript", "No speech was heard in ${file.name}.")
        return TranscribeOutcome.Text(text, engine.label)
    }

    private suspend fun viaGemini(engine: TranscribeEngine.Gemini, file: File, language: String?, conversationId: String?): TranscribeOutcome {
        if (file.length() > AV_INLINE_MAX_BYTES) {
            return TranscribeOutcome.Failed("too_large", "${file.name} is ${file.length() / (1024 * 1024)} MB; Gemini takes recordings up to ${AV_INLINE_MAX_BYTES / (1024 * 1024)} MB here.")
        }
        val provider = providerManager.getProviderByType(engine.provider)
        val result = try {
            withTimeoutOrNull(GEMINI_TIMEOUT_MS) {
                provider.generateBackgroundText(
                    source = "transcribe",
                    conversationId = conversationId,
                    providerSetting = engine.provider,
                    messages = geminiTranscribeMessages(file, language),
                    params = TextGenerationParams(
                        model = engine.model,
                        customHeaders = engine.model.customHeaders,
                        customBody = engine.model.customBodies,
                    ),
                )
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            Log.w(TAG, "Gemini transcription failed", e)
            return TranscribeOutcome.Failed("transcription_failed", "${engine.label}: ${withoutKeys(e.message ?: e.javaClass.simpleName).take(300)}")
        } ?: return TranscribeOutcome.Failed("timeout", "${engine.label} did not answer within 5 minutes.")
        val text = result.message.toText().trim()
        if (text.isEmpty() || text.equals("[no speech]", ignoreCase = true)) {
            return TranscribeOutcome.Failed("empty_transcript", "No speech was heard in ${file.name}.")
        }
        return TranscribeOutcome.Text(text, engine.label)
    }
}

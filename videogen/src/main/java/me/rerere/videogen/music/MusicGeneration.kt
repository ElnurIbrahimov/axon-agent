package me.rerere.videogen.music

import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.videogen.media.MediaBytes
import me.rerere.videogen.media.MediaGenerationException
import me.rerere.videogen.media.mediaBytes
import me.rerere.videogen.media.mediaJson
import me.rerere.videogen.media.mimeFor
import me.rerere.videogen.media.text
import me.rerere.videogen.provider.providers.postJson
import okhttp3.HttpUrl
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** A music service; [model] is the vendor's model id. */
sealed class MusicGenerationProviderSetting {
    abstract val apiKey: String
    abstract val model: String

    /** ElevenLabs Music: `POST /v1/music` answers with the audio. Docs: elevenlabs.io/docs/api-reference/music/compose */
    data class ElevenLabs(override val apiKey: String, override val model: String = "music_v2_5") : MusicGenerationProviderSetting()

    /** Google Lyria on the Gemini API's interactions endpoint. Docs: aistudio.google.com/docs/music-generation */
    data class Lyria(override val apiKey: String, override val model: String = "lyria-3-clip-preview") : MusicGenerationProviderSetting()

    /** Stability AI Stable Audio: multipart text-to-audio, raw bytes back. Docs: docs.stability.ai */
    data class StableAudio(override val apiKey: String, override val model: String = "stable-audio-2.5") : MusicGenerationProviderSetting()
}

val MusicGenerationProviderSetting.vendor: String
    get() = when (this) {
        is MusicGenerationProviderSetting.ElevenLabs -> "ElevenLabs Music"
        is MusicGenerationProviderSetting.Lyria -> "Google Lyria"
        is MusicGenerationProviderSetting.StableAudio -> "Stable Audio"
    }

/** Makes one track. Vendors take 10 s to a few minutes; [timeout] bounds the wait. */
class MusicGenerationManager(
    private val client: OkHttpClient,
    private val timeout: Duration = 6.minutes,
) {
    suspend fun generate(
        setting: MusicGenerationProviderSetting,
        prompt: String,
        durationSeconds: Int?,
        instrumental: Boolean,
    ): MediaBytes = withTimeout(timeout) {
        when (setting) {
            is MusicGenerationProviderSetting.ElevenLabs ->
                client.mediaBytes(elevenLabsMusicRequest(setting, prompt, durationSeconds, instrumental), setting.vendor)
                    .let { MediaBytes(it.bytes, mimeFor(it.mimeType, fallback = "audio/mpeg")) }
            is MusicGenerationProviderSetting.StableAudio ->
                client.mediaBytes(stableAudioRequest(setting, prompt, durationSeconds, instrumental), setting.vendor)
                    .let { MediaBytes(it.bytes, mimeFor(it.mimeType, fallback = "audio/mpeg")) }
            is MusicGenerationProviderSetting.Lyria ->
                lyriaAudio(client.mediaJson(lyriaRequest(setting, prompt, durationSeconds, instrumental), setting.vendor))
                    ?: throw MediaGenerationException(setting.vendor, null, "the reply carried no audio")
        }
    }
}

/** ElevenLabs takes 3 s to 10 min; without a length it picks one. */
internal fun elevenLabsMusicRequest(
    setting: MusicGenerationProviderSetting.ElevenLabs,
    prompt: String,
    durationSeconds: Int?,
    instrumental: Boolean,
): Request = Request.Builder()
    .url(
        HttpUrl.Builder().scheme("https").host("api.elevenlabs.io").addPathSegments("v1/music")
            .addQueryParameter("output_format", "mp3_44100_128").build()
    )
    .header("xi-api-key", setting.apiKey.trim())
    .postJson(buildJsonObject {
        put("prompt", prompt)
        put("model_id", setting.model)
        durationSeconds?.takeIf { it > 0 }?.let { put("music_length_ms", (it * 1000L).coerceIn(3_000L, 600_000L)) }
        put("force_instrumental", instrumental)
    })
    .build()

/** Stable Audio takes 1-190 s; it has no vocals switch, so the prompt says it. */
internal fun stableAudioRequest(
    setting: MusicGenerationProviderSetting.StableAudio,
    prompt: String,
    durationSeconds: Int?,
    instrumental: Boolean,
): Request = Request.Builder()
    .url("https://api.stability.ai/v2beta/audio/stable-audio-2/text-to-audio")
    .header("Authorization", "Bearer ${setting.apiKey.trim()}")
    .header("Accept", "audio/*")
    .post(
        MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("prompt", if (instrumental) "$prompt. Instrumental, no vocals." else prompt)
            .addFormDataPart("duration", (durationSeconds?.takeIf { it > 0 } ?: 30).coerceIn(1, 190).toString())
            .addFormDataPart("model", setting.model)
            .addFormDataPart("output_format", "mp3")
            .build()
    )
    .build()

internal const val LYRIA_API_REVISION = "2026-05-20"

/** Lyria takes text only; length and vocals ride in the prompt (the clip model is always 30 s). */
internal fun lyriaRequest(
    setting: MusicGenerationProviderSetting.Lyria,
    prompt: String,
    durationSeconds: Int?,
    instrumental: Boolean,
): Request {
    val input = buildString {
        append(prompt.trim())
        if (instrumental) append(" Instrumental only, no vocals.")
        durationSeconds?.takeIf { it > 0 }?.let { append(" About $it seconds long.") }
    }
    return Request.Builder()
        .url("https://generativelanguage.googleapis.com/v1beta/interactions")
        .header("x-goog-api-key", setting.apiKey.trim())
        .header("Api-Revision", LYRIA_API_REVISION)
        .postJson(buildJsonObject {
            put("model", setting.model)
            put("input", input)
        })
        .build()
}

/** The first `audio` content block's base64 `data` in the reply's steps (MP3 unless it says otherwise). */
internal fun lyriaAudio(body: JsonObject): MediaBytes? {
    fun find(element: JsonElement?): JsonObject? = when (element) {
        is JsonObject -> if (element.text("type") == "audio" && element.text("data") != null) element
            else element.values.firstNotNullOfOrNull { find(it) }
        is JsonArray -> element.firstNotNullOfOrNull { find(it) }
        else -> null
    }
    val audio = find(body["steps"]) ?: return null
    val bytes = try {
        Base64.getDecoder().decode(audio.text("data"))
    } catch (_: IllegalArgumentException) {
        return null
    }
    val declared = audio.text("mime_type") ?: audio.text("mimeType").orEmpty()
    return MediaBytes(bytes, mimeFor(declared, fallback = "audio/mpeg"))
}

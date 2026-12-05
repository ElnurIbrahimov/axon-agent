package me.rerere.tts.provider.providers

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.tts.model.AudioChunk
import me.rerere.tts.model.AudioFormat
import me.rerere.tts.model.TTSRequest
import me.rerere.tts.provider.TTSProvider
import me.rerere.tts.provider.TTSProviderException
import me.rerere.tts.provider.TTSProviderSetting
import me.rerere.common.http.await
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Base64
import java.util.concurrent.TimeUnit

/*
 * Cloud voices that answer one POST with the whole clip: Cartesia, Deepgram Aura, Hume Octave
 * and Inworld. Each request builder is pure (tested); the providers only send it.
 */

private const val TAG = "VoiceCloudTTS"
private val JSON_MEDIA = "application/json".toMediaType()
private val json = Json { ignoreUnknownKeys = true }

private val httpClient = OkHttpClient.Builder()
    .readTimeout(120, TimeUnit.SECONDS)
    .build()

private fun post(url: HttpUrl, body: JsonObject, headers: Map<String, String>): Request =
    Request.Builder().url(url).apply { headers.forEach { (name, value) -> header(name, value) } }
        .post(body.toString().toRequestBody(JSON_MEDIA))
        .build()

private fun https(host: String, path: String): HttpUrl.Builder =
    HttpUrl.Builder().scheme("https").host(host).addPathSegments(path)

/**
 * Sends [request] and returns the response bytes; a refusal becomes a [TTSProviderException].
 * Suspends instead of blocking, so stopping speech cancels the call.
 */
private suspend fun execute(vendor: String, request: Request): ByteArray {
    httpClient.newCall(request).await().use { response ->
        if (!response.isSuccessful) {
            Log.e(TAG, "$vendor TTS failed: ${response.code} ${response.body.string().take(500)}")
            throw TTSProviderException(
                message = "$vendor TTS request failed: ${response.code} ${response.message}",
                statusCode = response.code,
            )
        }
        return response.body.bytes()
    }
}

private fun mp3(vendor: String, model: String, request: Request, decode: (ByteArray) -> ByteArray = { it }): Flow<AudioChunk> = flow {
    val audio = decode(execute(vendor, request))
    emit(AudioChunk(data = audio, format = AudioFormat.MP3, isLast = true, metadata = mapOf("provider" to vendor, "model" to model)))
}.flowOn(Dispatchers.IO)

/** Cartesia Sonic: `POST /tts/bytes`, versioned by header. Docs: docs.cartesia.ai/api-reference/tts/bytes */
internal const val CARTESIA_VERSION = "2026-08-14"

internal fun cartesiaRequest(setting: TTSProviderSetting.Cartesia, text: String): Request = post(
    url = https("api.cartesia.ai", "tts/bytes").build(),
    body = buildJsonObject {
        put("model_id", setting.model)
        put("transcript", text)
        putJsonObject("voice") { put("id", setting.voiceId) }
        putJsonObject("output_format") {
            put("container", "mp3")
            put("sample_rate", 44_100)
            put("bit_rate", 128_000)
        }
        if (setting.language.isNotBlank()) put("language", setting.language.trim())
    },
    headers = mapOf("Authorization" to "Bearer ${setting.apiKey.trim()}", "Cartesia-Version" to CARTESIA_VERSION),
)

class CartesiaTTSProvider : TTSProvider<TTSProviderSetting.Cartesia> {
    override fun generateSpeech(context: Context, providerSetting: TTSProviderSetting.Cartesia, request: TTSRequest) =
        mp3("Cartesia", providerSetting.model, cartesiaRequest(providerSetting, request.text))
}

/** Deepgram Aura: `POST /v1/speak?model=<voice>`, the voice is the model. Docs: developers.deepgram.com */
internal fun deepgramSpeakRequest(setting: TTSProviderSetting.Deepgram, text: String): Request = post(
    url = https("api.deepgram.com", "v1/speak")
        .addQueryParameter("model", setting.model)
        .addQueryParameter("encoding", "mp3")
        .build(),
    body = buildJsonObject { put("text", text) },
    headers = mapOf("Authorization" to "Token ${setting.apiKey.trim()}"),
)

class DeepgramTTSProvider : TTSProvider<TTSProviderSetting.Deepgram> {
    override fun generateSpeech(context: Context, providerSetting: TTSProviderSetting.Deepgram, request: TTSRequest) =
        mp3("Deepgram", providerSetting.model, deepgramSpeakRequest(providerSetting, request.text))
}

/**
 * Hume Octave: `POST /v0/tts/file` returns the audio itself. The acting instructions travel as
 * the utterance `description`. Source: Hume's SDK (hume-python-sdk, tts raw client).
 */
internal fun humeRequest(setting: TTSProviderSetting.Hume, text: String): Request = post(
    url = https("api.hume.ai", "v0/tts/file").build(),
    body = buildJsonObject {
        putJsonArray("utterances") {
            addJsonObject {
                put("text", text)
                if (setting.voiceName.isNotBlank()) {
                    putJsonObject("voice") {
                        put("name", setting.voiceName.trim())
                        put("provider", setting.voiceProvider.ifBlank { "HUME_AI" })
                    }
                }
                if (setting.description.isNotBlank()) put("description", setting.description.trim())
                if (setting.speed != 1.0f) put("speed", setting.speed)
            }
        }
        putJsonObject("format") { put("type", "mp3") }
    },
    headers = mapOf("X-Hume-Api-Key" to setting.apiKey.trim()),
)

class HumeTTSProvider : TTSProvider<TTSProviderSetting.Hume> {
    override fun generateSpeech(context: Context, providerSetting: TTSProviderSetting.Hume, request: TTSRequest) =
        mp3("Hume", "octave", humeRequest(providerSetting, request.text))
}

/**
 * Inworld: `POST /tts/v1/voice` answers JSON with base64 `audioContent`. The key Inworld
 * issues is already the Basic credential. Source: Inworld TTS docs and quickstart.
 */
internal fun inworldRequest(setting: TTSProviderSetting.Inworld, text: String): Request = post(
    url = https("api.inworld.ai", "tts/v1/voice").build(),
    body = buildJsonObject {
        put("text", text)
        put("voiceId", setting.voiceId)
        put("modelId", setting.model)
        putJsonObject("audioConfig") { put("audioEncoding", "MP3") }
    },
    headers = mapOf("Authorization" to "Basic ${setting.apiKey.trim()}"),
)

/** The audio inside an Inworld reply. */
internal fun inworldAudio(body: ByteArray): ByteArray {
    val content = (json.parseToJsonElement(body.decodeToString()).jsonObject["audioContent"] as? JsonPrimitive)?.contentOrNull
        ?: throw TTSProviderException("Inworld TTS reply carried no audio", statusCode = 200)
    return Base64.getDecoder().decode(content)
}

class InworldTTSProvider : TTSProvider<TTSProviderSetting.Inworld> {
    override fun generateSpeech(context: Context, providerSetting: TTSProviderSetting.Inworld, request: TTSRequest) =
        mp3("Inworld", providerSetting.model, inworldRequest(providerSetting, request.text), ::inworldAudio)
}

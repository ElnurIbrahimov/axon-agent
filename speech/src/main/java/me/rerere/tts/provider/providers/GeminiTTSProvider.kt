package me.rerere.tts.provider.providers

import android.content.Context
import android.util.Base64
import android.util.Log
import me.rerere.common.android.Logging
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.tts.model.AudioChunk
import me.rerere.tts.model.AudioFormat
import me.rerere.tts.model.TTSRequest
import me.rerere.tts.provider.TTSProvider
import me.rerere.tts.provider.TTSProviderException
import me.rerere.tts.provider.TTSProviderSetting
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

private const val TAG = "GeminiTTSProvider"

/**
 * Gemini 3.8 TTS answers a unary call with a whole WAV file (RIFF header); the older preview
 * models sent bare 16-bit PCM. Wrapping a WAV in a second header would play the first header
 * as noise, so the bytes decide the format.
 */
internal fun geminiAudioFormat(audio: ByteArray): AudioFormat {
    val isWav = audio.size >= 12 &&
        String(audio, 0, 4, Charsets.US_ASCII) == "RIFF" &&
        String(audio, 8, 4, Charsets.US_ASCII) == "WAVE"
    return if (isWav) AudioFormat.WAV else AudioFormat.PCM
}

class GeminiTTSProvider : TTSProvider<TTSProviderSetting.Gemini> {
    private val httpClient = OkHttpClient.Builder()
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    data class GeminiTTSResponse(
        val candidates: List<Candidate>
    )

    @Serializable
    data class Candidate(
        val content: Content
    )

    @Serializable
    data class Content(
        val parts: List<Part>
    )

    @Serializable
    data class Part(
        val inlineData: InlineData
    )

    @Serializable
    data class InlineData(
        val data: String,
        val mimeType: String
    )

    override fun generateSpeech(
        context: Context,
        providerSetting: TTSProviderSetting.Gemini,
        request: TTSRequest
    ): Flow<AudioChunk> = flow {
        val requestBody = JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().apply {
                            put("text", request.text)
                        })
                    })
                })
            })
            put("generationConfig", JSONObject().apply {
                put("responseModalities", JSONArray().apply {
                    put("AUDIO")
                })
                put("speechConfig", JSONObject().apply {
                    put("voiceConfig", JSONObject().apply {
                        put("prebuiltVoiceConfig", JSONObject().apply {
                            put("voiceName", providerSetting.voiceName)
                        })
                    })
                })
            })
            put("model", providerSetting.model)
        }

        if (Logging.isDebugLoggingEnabled()) {
            Log.i(TAG, "generateSpeech: $requestBody")
        }

        val httpRequest = Request.Builder()
            .url("${providerSetting.baseUrl}/models/${providerSetting.model}:generateContent")
            .addHeader("x-goog-api-key", providerSetting.apiKey)
            .addHeader("Content-Type", "application/json")
            .post(requestBody.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val response = httpClient.newCall(httpRequest).execute()

        if (!response.isSuccessful) {
            val statusCode = response.code
            val statusMessage = response.message
            response.close()
            throw TTSProviderException(
                message = "Gemini TTS request failed: $statusCode $statusMessage",
                statusCode = statusCode
            )
        }

        val responseJson = response.body.string()
        val geminiResponse = json.decodeFromString<GeminiTTSResponse>(responseJson)

        if (geminiResponse.candidates.isEmpty() ||
            geminiResponse.candidates[0].content.parts.isEmpty()
        ) {
            throw Exception("No audio data returned from Gemini TTS")
        }

        val audioBase64 = geminiResponse.candidates[0].content.parts[0].inlineData.data
        val audioData = Base64.decode(audioBase64, Base64.DEFAULT)

        emit(
            AudioChunk(
                data = audioData,
                format = geminiAudioFormat(audioData),
                sampleRate = 24000, // Gemini TTS returns 24kHz 16-bit mono PCM
                isLast = true,
                metadata = mapOf(
                    "provider" to "gemini",
                    "model" to providerSetting.model,
                    "voice" to providerSetting.voiceName,
                    "sampleRate" to "24000",
                    "channels" to "1",
                    "bitDepth" to "16"
                )
            )
        )
    }
}

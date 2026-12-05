package me.rerere.asr.providers

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.asr.ASRController
import me.rerere.asr.ASRProviderSetting
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Base64

private val json = Json { ignoreUnknownKeys = true }

private fun parse(text: String): JsonObject? = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()

private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

private fun JsonObject.flag(key: String): Boolean = (get(key) as? JsonPrimitive)?.booleanOrNull == true

/** The controller for a streaming speech-to-text provider, or null when it has no key or is not one. */
fun newStreamingASRController(context: Context, client: OkHttpClient, provider: ASRProviderSetting): ASRController? {
    val protocol: () -> StreamingProtocol = when (provider) {
        is ASRProviderSetting.Deepgram -> if (provider.apiKey.isBlank()) return null else ({ DeepgramStreaming(provider) })
        is ASRProviderSetting.ElevenLabsScribe -> if (provider.apiKey.isBlank()) return null else ({ ElevenLabsScribeStreaming(provider) })
        is ASRProviderSetting.AssemblyAI -> if (provider.apiKey.isBlank()) return null else ({ AssemblyAIStreaming(provider) })
        is ASRProviderSetting.Soniox -> if (provider.apiKey.isBlank()) return null else ({ SonioxStreaming(provider) })
        else -> return null
    }
    return StreamingASRController(context, client, "StreamingASR-${provider::class.simpleName}", protocol)
}

/**
 * Deepgram live transcription: raw PCM in, `Results` out. `is_final` settles a stretch of
 * text; `speech_final` marks the end of the utterance after [ASRProviderSetting.Deepgram.endpointingMs]
 * of silence. Docs: developers.deepgram.com/reference/speech-to-text/listen-streaming
 */
internal class DeepgramStreaming(private val setting: ASRProviderSetting.Deepgram) : StreamingProtocol {
    override fun request(): Request {
        val url = HttpUrl.Builder().scheme("https").host("api.deepgram.com").addPathSegments("v1/listen")
            .addQueryParameter("model", setting.model.ifBlank { "nova-3" })
            .addQueryParameter("encoding", "linear16")
            .addQueryParameter("sample_rate", sampleRate.toString())
            .addQueryParameter("channels", "1")
            .addQueryParameter("interim_results", "true")
            .addQueryParameter("smart_format", "true")
            .addQueryParameter("endpointing", setting.endpointingMs.toString())
            .apply { if (setting.language.isNotBlank()) addQueryParameter("language", setting.language.trim()) }
            .build()
        return Request.Builder().url(url).header("Authorization", "Token ${setting.apiKey.trim()}").build()
    }

    override fun finishMessage(): String = """{"type":"CloseStream"}"""

    override fun keepAliveMessage(): String = """{"type":"KeepAlive"}"""

    override fun read(text: String): List<StreamEvent> {
        val event = parse(text) ?: return emptyList()
        return when (event.string("type")) {
            "Results" -> {
                val transcript = event["channel"]?.jsonObject?.get("alternatives")?.jsonArray
                    ?.firstOrNull()?.jsonObject?.string("transcript").orEmpty()
                if (event.flag("is_final")) {
                    listOf(StreamEvent.Final(transcript, endOfTurn = event.flag("speech_final")))
                } else {
                    listOf(StreamEvent.Partial(transcript))
                }
            }

            "Error" -> listOf(StreamEvent.Error(event.string("description") ?: event.string("message") ?: "Deepgram error"))
            else -> emptyList()
        }
    }
}

/**
 * ElevenLabs Scribe realtime: base64 PCM in JSON chunks, server VAD commits each utterance.
 * Docs: elevenlabs.io/docs/api-reference/speech-to-text/v-1-speech-to-text-realtime
 */
internal class ElevenLabsScribeStreaming(private val setting: ASRProviderSetting.ElevenLabsScribe) : StreamingProtocol {
    private var finishing = false

    override fun request(): Request {
        val url = HttpUrl.Builder().scheme("https").host("api.elevenlabs.io").addPathSegments("v1/speech-to-text/realtime")
            .addQueryParameter("model_id", setting.model.ifBlank { "scribe_v2_realtime" })
            .addQueryParameter("audio_format", "pcm_$sampleRate")
            .addQueryParameter("commit_strategy", "vad")
            .apply { if (setting.language.isNotBlank()) addQueryParameter("language_code", setting.language.trim()) }
            .build()
        return Request.Builder().url(url).header("xi-api-key", setting.apiKey.trim()).build()
    }

    override fun audioText(pcm: ByteArray, length: Int): String = chunk(Base64.getEncoder().encodeToString(pcm.copyOf(length)), commit = false)

    override fun finishMessage(): String {
        finishing = true
        return chunk("", commit = true)
    }

    private fun chunk(audio: String, commit: Boolean): String = buildJsonObject {
        put("message_type", "input_audio_chunk")
        put("audio_base_64", audio)
        put("commit", commit)
        put("sample_rate", sampleRate)
    }.toString()

    override fun read(text: String): List<StreamEvent> {
        val event = parse(text) ?: return emptyList()
        return when (event.string("message_type")) {
            "partial_transcript" -> listOf(StreamEvent.Partial(event.string("text").orEmpty()))
            "committed_transcript" -> listOfNotNull(
                StreamEvent.Final(event.string("text").orEmpty(), endOfTurn = true),
                StreamEvent.Finished.takeIf { finishing },
            )

            "session_started", "committed_transcript_with_timestamps" -> emptyList()
            else -> event.string("error")?.let { listOf(StreamEvent.Error(it)) } ?: emptyList()
        }
    }
}

/**
 * AssemblyAI Universal Streaming (v3): raw PCM in, `Turn` messages out. With formatted turns
 * a turn ends twice (raw, then formatted); the formatted one settles it, and a raw ending is
 * settled anyway once the next turn starts or the session terminates.
 * Docs: assemblyai.com/docs/api-reference/streaming-api/streaming-api
 */
internal class AssemblyAIStreaming(private val setting: ASRProviderSetting.AssemblyAI) : StreamingProtocol {
    private var pendingOrder: Int? = null
    private var pendingText = ""

    override fun request(): Request {
        val url = HttpUrl.Builder().scheme("https").host("streaming.assemblyai.com").addPathSegments("v3/ws")
            .addQueryParameter("sample_rate", sampleRate.toString())
            .addQueryParameter("encoding", "pcm_s16le")
            .addQueryParameter("format_turns", "true")
            .addQueryParameter("speech_model", setting.speechModel.ifBlank { "universal-3-6-pro" })
            .build()
        // AssemblyAI takes the bare key, no Bearer prefix.
        return Request.Builder().url(url).header("Authorization", setting.apiKey.trim()).build()
    }

    override fun finishMessage(): String = """{"type":"Terminate"}"""

    private fun settlePending(): List<StreamEvent> {
        if (pendingOrder == null) return emptyList()
        val text = pendingText
        pendingOrder = null
        pendingText = ""
        return listOf(StreamEvent.Final(text, endOfTurn = true))
    }

    override fun read(text: String): List<StreamEvent> {
        val event = parse(text) ?: return emptyList()
        return when (event.string("type")) {
            "Turn" -> {
                val order = (event["turn_order"] as? JsonPrimitive)?.intOrNull ?: 0
                val transcript = event.string("transcript").orEmpty()
                val earlier = if (pendingOrder != null && pendingOrder != order) settlePending() else emptyList()
                when {
                    event.flag("end_of_turn") && event.flag("turn_is_formatted") -> {
                        pendingOrder = null
                        pendingText = ""
                        earlier + StreamEvent.Final(transcript, endOfTurn = true)
                    }

                    event.flag("end_of_turn") -> {
                        pendingOrder = order
                        pendingText = transcript
                        earlier + StreamEvent.Partial(transcript)
                    }

                    else -> earlier + StreamEvent.Partial(transcript)
                }
            }

            "Termination" -> settlePending() + StreamEvent.Finished
            "Begin" -> emptyList()
            else -> event.string("error")?.let { listOf(StreamEvent.Error(it)) } ?: emptyList()
        }
    }
}

/**
 * Soniox real-time: a JSON config frame, then raw PCM; replies carry tokens, final ones sent
 * once and non-final ones re-sent until they settle. An `<end>` token (endpoint detection)
 * closes the utterance; an empty text frame ends the stream. Docs: docs.soniox.com
 */
internal class SonioxStreaming(private val setting: ASRProviderSetting.Soniox) : StreamingProtocol {
    private val settled = StringBuilder()

    override fun request(): Request = Request.Builder()
        .url("https://stt-rt.soniox.com/transcribe-websocket")
        .header("Authorization", "Bearer ${setting.apiKey.trim()}")
        .build()

    override fun openMessages(): List<String> = listOf(
        buildJsonObject {
            put("model", setting.model.ifBlank { "stt-rt-v6" })
            put("audio_format", "pcm_s16le")
            put("sample_rate", sampleRate)
            put("num_channels", 1)
            put("enable_endpoint_detection", true)
            if (setting.language.isNotBlank()) putJsonArray("language_hints") { add(JsonPrimitive(setting.language.trim())) }
        }.toString()
    )

    override fun finishMessage(): String = ""

    override fun keepAliveMessage(): String = """{"type":"keepalive"}"""

    override fun read(text: String): List<StreamEvent> {
        val event = parse(text) ?: return emptyList()
        event.string("error_message")?.let { return listOf(StreamEvent.Error(it)) }
        if (event["error_code"] != null) return listOf(StreamEvent.Error("Soniox error ${event["error_code"]}"))

        val events = mutableListOf<StreamEvent>()
        val tentative = StringBuilder()
        (event["tokens"] as? JsonArray).orEmpty().forEach { element ->
            val token = element as? JsonObject ?: return@forEach
            val piece = token.string("text").orEmpty()
            val final = token.flag("is_final")
            when {
                piece == "<end>" || piece == "<fin>" -> if (final) {
                    events += StreamEvent.Final(settled.toString(), endOfTurn = true)
                    settled.clear()
                }

                final -> settled.append(piece)
                else -> tentative.append(piece)
            }
        }
        val live = settled.toString() + tentative
        if (live.isNotBlank()) events += StreamEvent.Partial(live)
        if (event.flag("finished")) {
            if (settled.isNotBlank()) events += StreamEvent.Final(settled.toString())
            settled.clear()
            events += StreamEvent.Finished
        }
        return events
    }
}

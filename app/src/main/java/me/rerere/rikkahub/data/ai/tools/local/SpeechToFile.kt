package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolEffect
import me.rerere.rikkahub.data.ai.tools.withEffect
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.utils.stripMarkdown
import me.rerere.tts.model.AudioChunk
import me.rerere.tts.model.TTSRequest
import me.rerere.tts.provider.TTSProviderSetting

/**
 * text_to_speech's save_to_file: the chosen speech engine's audio ([speak], TTSManager.generateSpeech)
 * as one file (PCM wrapped as a WAV, MP3 and the rest kept as they came), saved with the chat's files
 * and returned as an Audio part. VERIFIED when the file reads back at the size written. With no
 * engine chosen ([provider] null) it says so.
 */
internal suspend fun speechToChatFile(
    text: String,
    provider: TTSProviderSetting?,
    speak: (TTSProviderSetting, TTSRequest) -> Flow<AudioChunk>,
    filesManager: FilesManager,
): List<UIMessagePart> {
    if (provider == null) {
        return fmTextPart(fmErrEnvelope("no_speech_engine", "No speech engine is chosen. Pick one in Settings -> Text to speech."))
    }
    val chunks = speak(provider, TTSRequest(text = text.stripMarkdown())).toList()
    val audio = me.rerere.tts.controller.speechFile(chunks)
    val uri = filesManager.createChatFilesByByteArrays(
        byteArrays = listOf(audio.bytes),
        displayName = "speech_${System.currentTimeMillis()}.${audio.extension}",
        mimeType = audio.mimeType,
    ).firstOrNull()
        ?: return fmTextPart(fmErrEnvelope("save_failed", "The speech could not be saved."))
    val written = uri.path?.let { java.io.File(it) }?.takeIf { it.isFile }?.length()
    val effect = if (written == audio.bytes.size.toLong()) ToolEffect.VERIFIED else ToolEffect.UNKNOWN
    return listOf(
        UIMessagePart.Audio(url = uri.toString()),
        UIMessagePart.Text(buildJsonObject {
            put("file", uri.toString())
            put("mime_type", audio.mimeType)
            put("bytes", audio.bytes.size)
        }.withEffect(effect).toString()),
    )
}

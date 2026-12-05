package me.rerere.tts.controller

import me.rerere.tts.model.AudioChunk
import me.rerere.tts.model.AudioFormat
import java.io.ByteArrayOutputStream

/** Spoken audio as one file: its bytes, MIME type and file extension. */
class SpeechFile(val bytes: ByteArray, val mimeType: String, val extension: String)

/**
 * The chunks a speech engine streamed (TTSManager.generateSpeech) as one audio file: raw PCM
 * becomes a WAV ([pcmToWav]); an engine's own format (MP3, WAV, OGG, ...) is kept as it came,
 * its chunks joined. Nothing spoken, or chunks in different formats, is an error.
 */
fun speechFile(chunks: List<AudioChunk>): SpeechFile {
    val spoken = chunks.filter { it.data.isNotEmpty() }
    require(spoken.isNotEmpty()) { "The speech engine returned no audio" }
    val format = spoken.first().format
    require(spoken.all { it.format == format }) { "The speech engine mixed audio formats: ${spoken.map { it.format }.distinct()}" }
    val joined = ByteArrayOutputStream().apply { spoken.forEach { write(it.data) } }.toByteArray()
    return when (format) {
        AudioFormat.PCM -> SpeechFile(pcmToWav(joined, spoken.first().sampleRate ?: DEFAULT_PCM_SAMPLE_RATE), "audio/wav", "wav")
        AudioFormat.WAV -> SpeechFile(joined, "audio/wav", "wav")
        AudioFormat.MP3 -> SpeechFile(joined, "audio/mpeg", "mp3")
        AudioFormat.OGG -> SpeechFile(joined, "audio/ogg", "ogg")
        AudioFormat.OPUS -> SpeechFile(joined, "audio/ogg", "opus")
        AudioFormat.AAC -> SpeechFile(joined, "audio/aac", "aac")
    }
}

/** The sample rate assumed for PCM a provider sent without one (the players use the same). */
const val DEFAULT_PCM_SAMPLE_RATE = 24_000

/** 16-bit little-endian PCM wrapped in a 44-byte RIFF/WAVE header. */
fun pcmToWav(
    pcm: ByteArray,
    sampleRate: Int,
    channels: Int = 1,
    bitsPerSample: Int = 16,
): ByteArray {
    val byteRate = sampleRate * channels * bitsPerSample / 8
    val out = ByteArrayOutputStream()
    with(out) {
        write("RIFF".toByteArray())
        write(intToBytes(36 + pcm.size))
        write("WAVE".toByteArray())
        write("fmt ".toByteArray())
        write(intToBytes(16))
        write(shortToBytes(1))
        write(shortToBytes(channels.toShort()))
        write(intToBytes(sampleRate))
        write(intToBytes(byteRate))
        write(shortToBytes((channels * bitsPerSample / 8).toShort()))
        write(shortToBytes(bitsPerSample.toShort()))
        write("data".toByteArray())
        write(intToBytes(pcm.size))
        write(pcm)
    }
    return out.toByteArray()
}

private fun intToBytes(value: Int) = byteArrayOf(
    (value and 0xFF).toByte(),
    ((value shr 8) and 0xFF).toByte(),
    ((value shr 16) and 0xFF).toByte(),
    ((value shr 24) and 0xFF).toByte(),
)

private fun shortToBytes(value: Short) = byteArrayOf(
    (value.toInt() and 0xFF).toByte(),
    ((value.toInt() shr 8) and 0xFF).toByte(),
)

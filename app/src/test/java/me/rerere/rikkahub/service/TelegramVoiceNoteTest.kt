package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.transcribe.TranscribeOutcome
import me.rerere.rikkahub.data.telegram.AttachmentKind
import me.rerere.rikkahub.data.telegram.TelegramAttachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * W3: Telegram voice notes without Termux. His own chat's notes are transcribed by the new fallback;
 * someone else's never cost a transcription call: a model that hears audio gets the clip, any other
 * model a stand-in asking them to type.
 */
class TelegramVoiceNoteTest {

    private fun downloaded(kind: AttachmentKind, path: String? = "/cache/telegram_inbox/42/voice.oga") = DownloadedAttachment(
        attachment = TelegramAttachment(fileId = "v", kind = kind, originalFileName = null, mimeType = "audio/ogg", sizeBytes = 10, durationSec = 3),
        savedPath = path,
        skipReason = null,
    )

    @Test
    fun someoneElsesVoiceNoteIsNeverTranscribed() = runBlocking {
        var calls = 0
        val transcribe: suspend (File) -> TranscribeOutcome = { calls++; TranscribeOutcome.Text("hi", "Groq") }
        val notes = listOf(downloaded(AttachmentKind.VOICE), downloaded(AttachmentKind.DOCUMENT, "/cache/a.pdf"))

        val deaf = voiceNotesFor(notes, fromOwner = false, modelHearsAudio = false, transcribe = transcribe)
        assertEquals(listOf(VOICE_NOTE_STAND_IN), deaf.notes)
        assertTrue(deaf.parts.isEmpty())

        val gemini = voiceNotesFor(
            listOf(downloaded(AttachmentKind.VOICE), downloaded(AttachmentKind.VIDEO_NOTE, "/cache/telegram_inbox/42/note.mp4")),
            fromOwner = false, modelHearsAudio = true, transcribe = transcribe,
        )
        assertEquals("file:///cache/telegram_inbox/42/voice.oga", (gemini.parts[0] as UIMessagePart.Audio).url)
        assertTrue(gemini.parts[1] is UIMessagePart.Video)
        assertTrue(gemini.notes.isEmpty())

        assertEquals("no transcription call in someone else's chat", 0, calls)
    }

    /**
     * Wave 2 (W m3): a clip the request can't carry (over the inline cap, or all of them over the
     * request budget) gets the stand-in, so the model never meets "[Audio not sent...]" while the
     * bot says it can hear it.
     */
    @Test
    fun someoneElsesClipTooBigForTheRequestGetsTheStandIn() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("voice").toFile()
        try {
            fun clip(name: String, bytes: Long) = File(dir, name).also { f -> java.io.RandomAccessFile(f, "rw").use { it.setLength(bytes) } }.path
            val mb = 1024L * 1024
            val never: suspend (File) -> TranscribeOutcome = { error("no transcription in someone else's chat") }
            val big = voiceNotesFor(listOf(downloaded(AttachmentKind.VOICE, clip("big.oga", 15 * mb))), fromOwner = false, modelHearsAudio = true, transcribe = never)
            assertEquals(listOf(VOICE_NOTE_STAND_IN), big.notes)
            assertTrue(big.parts.isEmpty())
            val two = voiceNotesFor(
                listOf(downloaded(AttachmentKind.VOICE, clip("a.oga", 8 * mb)), downloaded(AttachmentKind.AUDIO, clip("b.m4a", 8 * mb))),
                fromOwner = false, modelHearsAudio = true, transcribe = never,
            )
            assertEquals(listOf(VOICE_NOTE_STAND_IN), two.notes)
            assertTrue(two.parts.isEmpty())
            val small = voiceNotesFor(listOf(downloaded(AttachmentKind.VOICE, clip("s.oga", 2 * mb))), fromOwner = false, modelHearsAudio = true, transcribe = never)
            assertEquals(1, small.parts.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun hisVoiceNoteIsTranscribed() = runBlocking {
        val heard = mutableListOf<String>()
        val result = voiceNotesFor(listOf(downloaded(AttachmentKind.VOICE)), fromOwner = true, modelHearsAudio = true) { file ->
            heard += file.name
            TranscribeOutcome.Text("Sabah saat 9-da xatırlat", "Groq whisper-large-v3-turbo")
        }
        assertEquals(listOf("voice.oga"), heard)
        assertEquals(1, result.transcribed)
        assertTrue(result.parts.isEmpty())
        assertTrue(result.notes.single(), result.notes.single().contains("Sabah saat 9-da xatırlat"))

        val failed = voiceNotesFor(listOf(downloaded(AttachmentKind.VOICE)), fromOwner = true, modelHearsAudio = false) {
            TranscribeOutcome.Failed("key_refused", "Groq refused the key (HTTP 401).")
        }
        assertEquals(listOf("Groq refused the key (HTTP 401)."), failed.failures)
        assertTrue(failed.notes.single().contains("not transcribed"))

        val none = voiceNotesFor(listOf(downloaded(AttachmentKind.VOICE)), fromOwner = true, modelHearsAudio = false) { TranscribeOutcome.NoService }
        assertTrue(none.noService)
        assertTrue(none.notes.isEmpty())
    }

    /** Wave 2 (W m4): only a Gemini chat model hears audio; Gemma or an image model on Google does not. */
    @Test
    fun onlyAGeminiChatModelHearsAudio() {
        val google = me.rerere.ai.provider.ProviderSetting.Google(apiKey = "k")
        fun model(id: String) = me.rerere.ai.provider.Model(modelId = id, type = me.rerere.ai.provider.ModelType.CHAT)
        assertTrue(chatModelHearsAudio(model("gemini-3-flash"), google))
        assertFalse(chatModelHearsAudio(model("gemma-3-27b-it"), google))
        assertFalse(chatModelHearsAudio(model("gemini-2.5-flash-image"), google))
        assertFalse("not Google at all", chatModelHearsAudio(model("gemini-3-flash"), me.rerere.ai.provider.ProviderSetting.OpenAI()))
    }

    /**
     * Wave 2 (W m2, ruling: whisper first): his Telegram voice note goes through transcribe_audio_file
     * (whisper in Termux first, then the cloud), and its answer is read back as the outcome.
     */
    @Test
    fun aTranscriptionAnswerIsReadBack() = runBlocking {
        fun answering(json: String) = me.rerere.ai.core.Tool(name = "transcribe_audio_file", description = "t", execute = { listOf(UIMessagePart.Text(json)) })
        val file = File("/cache/telegram_inbox/7/voice.oga")
        assertEquals(
            TranscribeOutcome.Text("Sabah saat 9-da", "whisper.cpp in Termux (ggml-tiny.bin)"),
            transcribeVoiceNote(answering("""{"text":"Sabah saat 9-da","model":"ggml-tiny.bin"}"""), file),
        )
        assertEquals(TranscribeOutcome.Text("hi", "Groq"), transcribeVoiceNote(answering("""{"text":"hi","engine":"Groq"}"""), file))
        assertEquals(TranscribeOutcome.NoService, transcribeVoiceNote(answering("""{"error":"no_transcription_service","detail":"x"}"""), file))
        assertEquals(TranscribeOutcome.Failed("key_refused", "Groq refused the key"), transcribeVoiceNote(answering("""{"error":"key_refused","detail":"Groq refused the key"}"""), file))
    }
}

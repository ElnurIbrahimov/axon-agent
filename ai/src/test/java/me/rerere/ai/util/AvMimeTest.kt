package me.rerere.ai.util

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

/**
 * X9: audio and video sent to the model keep their real type (a .webm clip was labelled mp4, a
 * voice note mp3), and a file too big to send inline (over 20 MB, Gemini's request limit) is
 * refused with a reason the model can pass on, not silently dropped.
 */
class AvMimeTest {

    private fun temp(name: String, bytes: ByteArray = byteArrayOf(1, 2, 3)): File =
        File(kotlin.io.path.createTempDirectory("av-mime").toFile(), name).apply { writeBytes(bytes); deleteOnExit() }

    /** The file:// URL the app stores for a local file. */
    private fun url(file: File) = "file://" + file.absolutePath.replace('\\', '/').let { if (it.startsWith("/")) it else "/$it" }

    @Test
    fun `each clip is labelled with its own type`() {
        assertEquals("video/webm", avMimeType(temp("clip.webm"), video = true))
        assertEquals("video/mov", avMimeType(temp("clip.mov"), video = true))
        assertEquals("video/3gpp", avMimeType(temp("clip.3gp"), video = true))
        assertEquals("video/mp4", avMimeType(temp("clip.mp4"), video = true))
        assertEquals("audio/ogg", avMimeType(temp("note.ogg"), video = false))
        // Fix round 1, m3: only Gemini's documented audio types (wav, mp3, aiff, aac, ogg, flac).
        assertEquals("audio/aac", avMimeType(temp("note.m4a"), video = false))
        assertEquals("audio/aac", avMimeType(temp("voice.mp4"), video = false))
        assertEquals("audio/ogg", avMimeType(temp("voice.opus"), video = false))
        assertEquals("audio/wav", avMimeType(temp("note.wav"), video = false))
        assertEquals("audio/flac", avMimeType(temp("note.flac"), video = false))
        assertEquals("audio/mp3", avMimeType(temp("note.mp3"), video = false))
    }

    @Test
    fun `a file with no extension is read by its first bytes`() {
        assertEquals("audio/ogg", avMimeType(temp("note", "OggS".toByteArray() + ByteArray(8)), video = false))
        assertEquals("audio/wav", avMimeType(temp("note", "RIFF".toByteArray() + ByteArray(4) + "WAVE".toByteArray()), video = false))
        assertEquals("video/webm", avMimeType(temp("clip", byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0)), video = true))
    }

    @Test
    fun `the data url carries the real type`() {
        val clip = temp("clip.webm")
        assertTrue(UIMessagePart.Video(url(clip)).encodeBase64().getOrThrow().startsWith("data:video/webm;base64,"))
        val note = temp("note.ogg")
        assertTrue(UIMessagePart.Audio(url(note)).encodeBase64().getOrThrow().startsWith("data:audio/ogg;base64,"))
    }

    @Test
    fun `gemini gets the real type in inlineData`() {
        val contents = buildContents(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("what is this?"), UIMessagePart.Video(url(temp("clip.webm"))))))
        val inline = contents.single().jsonObject["parts"]!!.jsonArray[1].jsonObject["inlineData"]!!.jsonObject
        assertEquals("video/webm", inline["mimeType"]!!.jsonPrimitive.content)
    }

    @Test
    fun avOverCapRefused() {
        val big = File(kotlin.io.path.createTempDirectory("av-big").toFile(), "long.mp4").apply { deleteOnExit() }
        RandomAccessFile(big, "rw").use { it.setLength(AV_INLINE_MAX_BYTES + 1) }
        val failure = UIMessagePart.Video(url(big)).encodeBase64().exceptionOrNull()
        assertTrue("got $failure", failure is AvTooLargeException)
        // Fix round 1, m2: 14 MB raw, so the base64 stays under Gemini's 20 MB request.
        assertTrue(failure!!.message!!, failure.message!!.contains("14 MB"))

        // The model is told, in place of the clip, so it can say why it can't watch it.
        val contents = buildContents(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("watch this"), UIMessagePart.Video(url(big)))))
        val parts = contents.single().jsonObject["parts"]!!.jsonArray
        assertEquals(2, parts.size)
        val note = parts[1].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(note, note.contains("long.mp4") && note.contains("14 MB"))
    }

    private fun buildContents(message: UIMessage): JsonArray {
        val method = GoogleProvider::class.java.getDeclaredMethod("buildContents", List::class.java)
        method.isAccessible = true
        return method.invoke(GoogleProvider(OkHttpClient()), listOf(message)) as JsonArray
    }
}

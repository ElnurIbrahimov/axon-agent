package me.rerere.ai.util

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

/**
 * Fix round 1, I2: audio and video the app or the assistant made (a posted video, a saved speech
 * file) are never sent to Gemini again; a one-line stand-in says what they were. Clips he attached
 * go inline under one budget per request (14 MB raw, newest first); older ones get a note.
 */
class GeneratedMediaInlineTest {

    private fun clip(name: String, bytes: Long): File =
        File(kotlin.io.path.createTempDirectory("gen-av").toFile(), name).apply {
            RandomAccessFile(this, "rw").use { it.setLength(bytes) }
            deleteOnExit()
        }

    private fun url(file: File) = "file://" + file.absolutePath.replace('\\', '/').let { if (it.startsWith("/")) it else "/$it" }

    private fun contents(vararg messages: UIMessage): JsonArray {
        val method = GoogleProvider::class.java.getDeclaredMethod("buildContents", List::class.java)
        method.isAccessible = true
        return method.invoke(GoogleProvider(OkHttpClient()), messages.toList()) as JsonArray
    }

    private fun JsonArray.parts(): List<JsonObject> = flatMap { it.jsonObject["parts"]!!.jsonArray.map { p -> p.jsonObject } }

    private val mb = 1024L * 1024

    @Test
    fun `a video the assistant posted is never sent again`() {
        val video = clip("video_abc_1.mp4", 15 * mb)
        val sent = contents(
            UIMessage.user("make me a video"),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Your video is ready"), UIMessagePart.Video(url(video)))),
            UIMessage.user("nice, now another"),
        )
        val parts = sent.parts()
        assertFalse("no inline data at all", parts.any { it.containsKey("inlineData") })
        assertTrue(parts.toString(), parts.any { it["text"]?.jsonPrimitive?.content.orEmpty().let { t -> "video_abc_1.mp4" in t && "not re-sent" in t } })
    }

    @Test
    fun `speech a tool saved becomes a stand-in in its result`() {
        val wav = clip("speech_1.wav", 3 * mb)
        val tool = UIMessagePart.Tool(
            toolCallId = "c1",
            toolName = "text_to_speech",
            input = """{"text":"hi","save_to_file":true}""",
            output = listOf(UIMessagePart.Audio(url(wav)), UIMessagePart.Text("""{"file":"x"}""")),
        )
        val sent = contents(UIMessage.user("read it"), UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool)), UIMessage.user("thanks"))
        val text = sent.toString()
        assertFalse(text, text.contains("inlineData"))
        assertTrue(text, text.contains("speech_1.wav made by text_to_speech, not re-sent"))
    }

    @Test
    fun `his clips go newest first under one request budget`() {
        val older = clip("older.mp4", 9 * mb)
        val newer = clip("newer.mp4", 9 * mb)
        val sent = contents(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("first"), UIMessagePart.Video(url(older)))),
            UIMessage.assistant("ok"),
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("second"), UIMessagePart.Video(url(newer)))),
        )
        val users = sent.filter { it.jsonObject["role"]!!.jsonPrimitive.content == "user" }.map { it.jsonObject["parts"]!!.jsonArray }
        assertTrue("the newer clip goes inline", users.last().any { it.jsonObject.containsKey("inlineData") })
        val olderNote = users.first().map { it.jsonObject["text"]?.jsonPrimitive?.content.orEmpty() }.single { "older.mp4" in it }
        assertTrue(olderNote, olderNote.contains("not sent: over the size limit"))
        assertEquals(1, sent.parts().count { it.containsKey("inlineData") })
    }
}

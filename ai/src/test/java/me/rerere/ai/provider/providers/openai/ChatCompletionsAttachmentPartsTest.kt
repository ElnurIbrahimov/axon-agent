package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.provider.Modality
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-22 ten-lens L02-5 - an audio/video attachment used to be dropped while the wrapper
 * object was still emitted, so a turn carrying only an attachment serialised as
 * `"content": []` and the provider answered with an opaque "content must not be empty" 400.
 */
class ChatCompletionsAttachmentPartsTest {

    private val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())

    private fun buildMessages(messages: List<UIMessage>): JsonArray {
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildMessages",
            List::class.java,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            List::class.java,
        )
        method.isAccessible = true
        return method.invoke(
            api,
            messages,
            true,
            false,
            false,
            listOf(Modality.TEXT, Modality.IMAGE),
        ) as JsonArray
    }

    @Test
    fun `an audio-only turn becomes a named placeholder, not an empty content array`() {
        val messages = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Audio("file:///memo.m4a")),
            ),
        )
        val content = buildMessages(messages)
            .first()
            .jsonObject["content"]!!
            .jsonArray

        assertTrue("content must not be empty", content.isNotEmpty())
        val text = content.first().jsonObject["text"]!!.jsonPrimitive.content
        assertTrue("the drop must be named", text.contains("audio/video attachment omitted"))
    }

    @Test
    fun `an image whose file is gone becomes a named placeholder, not an empty text block`() {
        // OpenAI rejects {"type":"text","text":""}; a deleted attachment used to turn every later
        // request in the conversation into the same 400.
        val messages = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Text("what is this?"),
                    UIMessagePart.Image("file:///gone/photo.png"),
                ),
            ),
        )
        val content = buildMessages(messages).first().jsonObject["content"]!!.jsonArray
        val texts = content.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.content }
        assertTrue("no empty text block: $texts", texts.none { it.isEmpty() })
        assertTrue("the drop must be named: $texts", texts.any { it.contains("image", ignoreCase = true) })
    }

    @Test
    fun `a video-only turn becomes the same placeholder`() {
        val messages = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Video("file:///clip.mp4")),
            ),
        )
        val content = buildMessages(messages).first().jsonObject["content"]!!.jsonArray
        assertTrue(content.isNotEmpty())
        assertEquals(
            "[audio/video attachment omitted: this provider cannot read it]",
            content.first().jsonObject["text"]!!.jsonPrimitive.content,
        )
    }
}

package me.rerere.ai.provider.providers.claude

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-22 ten-lens L02-5 - a turn carrying only parts Claude cannot represent (audio/video)
 * used to serialise as `"content": []`, which Anthropic rejects outright; the conversation then
 * could not continue until the attachment was deleted.
 */
class ClaudeAttachmentPartsTest {

    private val provider = ClaudeProvider(OkHttpClient())

    private fun buildMessages(messages: List<UIMessage>): JsonArray {
        val method = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessages",
            List::class.java,
            Boolean::class.javaPrimitiveType,
            ClaudePromptCacheTtl::class.java,
        )
        method.isAccessible = true
        return method.invoke(provider, messages, false, ClaudePromptCacheTtl.FIVE_MINUTES) as JsonArray
    }

    @Test
    fun `an audio-only turn keeps a text block naming the drop`() {
        val messages = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Audio("file:///memo.m4a")),
            ),
        )
        val content = buildMessages(messages).first().jsonObject["content"]!!.jsonArray

        assertTrue("content must not be empty", content.isNotEmpty())
        assertEquals("text", content.first().jsonObject["type"]!!.jsonPrimitive.content)
        assertTrue(
            content.first().jsonObject["text"]!!.jsonPrimitive.content
                .contains("cannot read it"),
        )
    }

    @Test
    fun `an image whose file is gone becomes a named placeholder, not an empty text block`() {
        // Anthropic rejects an empty text block; a deleted attachment used to turn every later
        // request in the conversation into the same 400.
        val messages = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text("what is this?"), UIMessagePart.Image("file:///gone/photo.png")),
            ),
        )
        val content = buildMessages(messages).first().jsonObject["content"]!!.jsonArray
        val texts = content.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.content }
        assertTrue("no empty text block: $texts", texts.none { it.isEmpty() })
        assertTrue("the drop must be named: $texts", texts.any { it.contains("image", ignoreCase = true) })
    }

    @Test
    fun `a normal text turn is unchanged`() {
        val messages = listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi"))))
        val content = buildMessages(messages).first().jsonObject["content"]!!.jsonArray
        assertEquals("hi", content.single().jsonObject["text"]!!.jsonPrimitive.content)
    }
}

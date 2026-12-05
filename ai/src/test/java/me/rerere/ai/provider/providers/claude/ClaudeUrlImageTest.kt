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
import org.junit.Test

/** A web image goes to Claude by URL; it used to be sent as base64 of the URL text. */
class ClaudeUrlImageTest {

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
    fun `an https image is sent as a url source`() {
        val messages = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Image("https://example.com/cat.png"), UIMessagePart.Text("what is this")),
            ),
        )
        val content = buildMessages(messages).first().jsonObject["content"]!!.jsonArray
        val image = content.first { it.jsonObject["type"]!!.jsonPrimitive.content == "image" }.jsonObject
        val source = image["source"]!!.jsonObject
        assertEquals("url", source["type"]!!.jsonPrimitive.content)
        assertEquals("https://example.com/cat.png", source["url"]!!.jsonPrimitive.content)
    }
}

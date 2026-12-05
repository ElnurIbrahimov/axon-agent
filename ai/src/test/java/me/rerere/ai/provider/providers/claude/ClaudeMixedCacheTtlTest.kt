package me.rerere.ai.provider.providers.claude

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The mixed cache lifetime keeps tools and the system prompt for an hour and the conversation
 * for 5 minutes; the hour is asked for only on Anthropic's own API. Longer entries must come
 * first, which the request order (tools, system, messages, automatic tail) gives.
 */
class ClaudeMixedCacheTtlTest {

    private val provider = ClaudeProvider(OkHttpClient())

    private fun request(ttl: ClaudePromptCacheTtl, baseUrl: String = "https://api.anthropic.com/v1"): JsonObject {
        val method = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessageRequest",
            ProviderSetting.Claude::class.java,
            List::class.java,
            TextGenerationParams::class.java,
            Boolean::class.javaPrimitiveType,
        )
        method.isAccessible = true
        val setting = ProviderSetting.Claude(baseUrl = baseUrl, promptCaching = true, promptCacheTtl = ttl)
        val messages = listOf(
            UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text("You are helpful."))),
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi"))),
        )
        val params = TextGenerationParams(model = Model(modelId = "claude-opus-5-5"))
        return method.invoke(provider, setting, messages, params, false) as JsonObject
    }

    private fun JsonObject.systemTtl(): String? =
        this["system"]!!.jsonArray.last().jsonObject["cache_control"]!!.jsonObject["ttl"]?.jsonPrimitive?.content

    private fun JsonObject.topLevelTtl(): String? =
        this["cache_control"]!!.jsonObject["ttl"]?.jsonPrimitive?.content

    @Test
    fun `mixed keeps the system prompt an hour and the tail five minutes`() {
        val body = request(ClaudePromptCacheTtl.MIXED)
        assertEquals("1h", body.systemTtl())
        assertNull(body.topLevelTtl())
    }

    @Test
    fun `mixed on a gateway asks for no hour`() {
        assertNull(request(ClaudePromptCacheTtl.MIXED, baseUrl = "https://gw.example/v1").systemTtl())
    }

    @Test
    fun `the fixed choices are unchanged`() {
        assertNull(request(ClaudePromptCacheTtl.FIVE_MINUTES).systemTtl())
        val hour = request(ClaudePromptCacheTtl.ONE_HOUR)
        assertEquals("1h", hour.systemTtl())
        assertEquals("1h", hour.topLevelTtl())
    }

    @Test
    fun `new claude providers default to mixed`() {
        assertEquals(ClaudePromptCacheTtl.MIXED, ProviderSetting.Claude().promptCacheTtl)
    }
}

package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.configureSessionHeaders
import me.rerere.common.crypto.sha256Hex
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** xAI only reuses a conversation's prompt cache when every turn carries the same routing key. */
class XaiPromptCacheKeyTest {

    private val api = ResponseAPI(OkHttpClient())
    private fun params(sessionId: String?) = TextGenerationParams(
        model = Model(modelId = "grok-4", displayName = "grok-4"),
        sessionId = sessionId,
    )
    private fun body(baseUrl: String, sessionId: String?) = api.buildRequestBody(
        ProviderSetting.OpenAI(baseUrl = baseUrl), listOf(UIMessage.user("hi")), params(sessionId), stream = true,
    )

    @Test
    fun `xai responses requests carry a hashed per-conversation cache key`() {
        val first = body("https://api.x.ai/v1", "conv-1")["prompt_cache_key"]?.jsonPrimitive?.content
        val second = body("https://api.x.ai/v1", "conv-1")["prompt_cache_key"]?.jsonPrimitive?.content
        assertEquals(sha256Hex("conv-1"), first)
        assertEquals(first, second)
        assertFalse(first!!.contains("conv-1"))
    }

    @Test
    fun `other hosts and sessionless requests get no cache key`() {
        // OpenAI documents the same field; it gets the same hashed key.
        assertEquals(sha256Hex("conv-1"), body("https://api.openai.com/v1", "conv-1")["prompt_cache_key"]?.jsonPrimitive?.content)
        assertNull(body("https://api.deepseek.com/v1", "conv-1")["prompt_cache_key"])
        assertNull(body("https://api.x.ai/v1", null)["prompt_cache_key"])
    }

    @Test
    fun `xai chat completions requests carry the conversation header`() {
        val xai = Request.Builder().url("https://api.x.ai/v1/chat/completions")
            .configureSessionHeaders("https://api.x.ai/v1", "conv-1").build()
        assertEquals(sha256Hex("conv-1"), xai.header("x-grok-conv-id"))
        val other = Request.Builder().url("https://api.openai.com/v1/chat/completions")
            .configureSessionHeaders("https://api.openai.com/v1", "conv-1").build()
        assertNull(other.header("x-grok-conv-id"))
    }
}

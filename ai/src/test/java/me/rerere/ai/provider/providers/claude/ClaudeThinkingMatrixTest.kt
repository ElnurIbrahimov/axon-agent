package me.rerere.ai.provider.providers.claude

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Thinking, effort and sampling are chosen per Claude model, not per server: Opus 5.5 and
 * Fable reject `thinking: disabled`, Sonnet 5.5 (and only it) turns thinking off with
 * `between_tools`, the 4.5-and-older models still need `budget_tokens`, and the newest reject
 * temperature/top_p. MiniMax's always-thinking models take an effort and nothing else.
 */
class ClaudeThinkingMatrixTest {

    private val provider = ClaudeProvider(OkHttpClient())

    private fun request(
        modelId: String,
        level: ReasoningLevel,
        maxTokens: Int? = null,
        temperature: Float? = 0.7f,
        baseUrl: String = "https://api.anthropic.com/v1",
        dialect: String = "auto",
        abilities: List<ModelAbility> = listOf(ModelAbility.REASONING),
    ): JsonObject {
        val method = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessageRequest",
            ProviderSetting.Claude::class.java,
            List::class.java,
            TextGenerationParams::class.java,
            Boolean::class.javaPrimitiveType,
        )
        method.isAccessible = true
        val setting = ProviderSetting.Claude(baseUrl = baseUrl, thinkingDialect = dialect)
        val params = TextGenerationParams(
            model = Model(modelId = modelId, abilities = abilities),
            maxTokens = maxTokens,
            reasoningLevel = level,
            temperature = temperature,
            topP = 0.9f,
        )
        val messages = listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi"))))
        return method.invoke(provider, setting, messages, params, false) as JsonObject
    }

    private fun JsonObject.thinkingType(): String? = this["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content
    private fun JsonObject.effort(): String? = this["output_config"]?.jsonObject?.get("effort")?.jsonPrimitive?.content

    @Test
    fun `model ids are recognised in their usual spellings`() {
        assertEquals(ClaudeOff.OMIT_LOW_EFFORT, claudeCapsFor("claude-opus-5-5")?.off)
        assertEquals(ClaudeOff.OMIT_LOW_EFFORT, claudeCapsFor("anthropic/claude-opus-5-5")?.off)
        assertEquals(ClaudeOff.OMIT_LOW_EFFORT, claudeCapsFor("us.anthropic.claude-fable-5-1")?.off)
        assertEquals(ClaudeOff.BETWEEN_TOOLS, claudeCapsFor("claude-sonnet-5-5")?.off)
        assertFalse(claudeCapsFor("claude-opus-4-5-20251101")!!.adaptive)
        assertFalse(claudeCapsFor("claude-3-7-sonnet-latest")!!.adaptive)
        assertFalse(claudeCapsFor("claude-haiku-4-5@20251001")!!.adaptive)
        assertTrue(claudeCapsFor("claude-opus-4-6")!!.samplingAllowed)
        assertEquals("a future Opus takes the newest profile", ClaudeOff.OMIT_LOW_EFFORT, claudeCapsFor("claude-opus-6")?.off)
        assertNull(claudeCapsFor("deepseek-v4"))
        assertNull(claudeCapsFor("claude-x"))
    }

    @Test
    fun `opus 5_5 with reasoning off sends no disabled thinking, just low effort`() {
        // Left out, thinking runs adaptive on this model anyway. Anthropic's own API gets it spelled
        // out so the request can carry block_binding (ClaudeThinkingBindingTest); a gateway gets none.
        val body = request("claude-opus-5-5", ReasoningLevel.OFF)
        assertEquals("adaptive", body.thinkingType())
        assertEquals("low", body.effort())
        assertFalse("sampling is rejected", body.containsKey("temperature") || body.containsKey("top_p"))
        assertNull(request("claude-opus-5-5", ReasoningLevel.OFF, baseUrl = "https://gw.example/v1").thinkingType())
    }

    @Test
    fun `a small title request on opus 5_5 is not a 400 and has room to answer`() {
        val body = request("claude-opus-5-5", ReasoningLevel.MEDIUM, maxTokens = 512)
        assertFalse("never the rejected disabled shape", body.thinkingType() == "disabled")
        assertEquals(ALWAYS_THINKING_MIN_MAX_TOKENS, body["max_tokens"]!!.jsonPrimitive.int)
        assertEquals("medium", body.effort())
    }

    @Test
    fun `sonnet 5_5 turns thinking off with between_tools`() {
        val body = request("claude-sonnet-5-5", ReasoningLevel.OFF)
        assertEquals("between_tools", body.thinkingType())
        assertEquals(setOf("type"), body["thinking"]!!.jsonObject.keys)
        assertNull(body.effort())
    }

    @Test
    fun `haiku 5_5 can still disable thinking`() {
        assertEquals("disabled", request("claude-haiku-5-5", ReasoningLevel.OFF).thinkingType())
    }

    @Test
    fun `effort is clamped to what the model accepts`() {
        assertEquals("high", request("claude-opus-4-6", ReasoningLevel.XHIGH).effort())
        assertEquals("xhigh", request("claude-opus-5-5", ReasoningLevel.XHIGH).effort())
        assertEquals("adaptive", request("claude-opus-5-5", ReasoningLevel.HIGH).thinkingType())
    }

    @Test
    fun `haiku 4_5 uses budget_tokens even on anthropic's own api`() {
        val body = request("claude-haiku-4-5", ReasoningLevel.LOW)
        assertEquals("enabled", body.thinkingType())
        assertTrue(body["thinking"]!!.jsonObject.containsKey("budget_tokens"))
    }

    @Test
    fun `a gateway forwarding opus 5_5 gets the adaptive shape, an explicit classic setting still wins`() {
        assertEquals("adaptive", request("claude-opus-5-5", ReasoningLevel.HIGH, baseUrl = "https://gw.example/v1").thinkingType())
        assertEquals(
            "enabled",
            request("claude-opus-5-5", ReasoningLevel.HIGH, baseUrl = "https://gw.example/v1", dialect = "classic").thinkingType(),
        )
    }

    @Test
    fun `sampling goes out only where the model takes it, with thinking off`() {
        val older = request("claude-opus-4-6", ReasoningLevel.OFF)
        assertTrue(older.containsKey("temperature"))
        assertTrue(older.containsKey("top_p"))
        assertFalse(request("claude-opus-4-6", ReasoningLevel.HIGH).containsKey("top_p"))
    }

    @Test
    fun `the classic budget never exceeds the max_tokens actually sent`() {
        val body = request("claude-x", ReasoningLevel.MAX, baseUrl = "https://api.minimax.io/anthropic/v1")
        val maxTokens = body["max_tokens"]!!.jsonPrimitive.int
        val budget = body["thinking"]!!.jsonObject["budget_tokens"]!!.jsonPrimitive.int
        assertTrue("budget $budget < max_tokens $maxTokens", budget < maxTokens)
    }

    @Test
    fun `sonnet 5_6 off is low effort, never between_tools or disabled`() {
        val body = request("claude-sonnet-5-6", ReasoningLevel.OFF)
        assertEquals("adaptive", body.thinkingType())
        assertEquals("low", body.effort())
        assertNull(request("claude-sonnet-5-6", ReasoningLevel.OFF, baseUrl = "https://gw.example/v1").thinkingType())
        assertEquals("between_tools", request("claude-sonnet-5-5", ReasoningLevel.OFF).thinkingType())
    }

    @Test
    fun `a small sonnet 5_6 request has room to answer after thinking`() {
        // The title and check-up helpers ask for 200 to 512 tokens, with thinking off.
        val body = request("claude-sonnet-5-6", ReasoningLevel.OFF, maxTokens = 200)
        assertEquals("low", body.effort())
        assertEquals(ALWAYS_THINKING_MIN_MAX_TOKENS, body["max_tokens"]!!.jsonPrimitive.int)
        assertEquals("high", request("claude-sonnet-5-6", ReasoningLevel.HIGH).effort())
    }

    @Test
    fun `minimax's always-thinking models get an effort and no thinking field`() {
        val url = "https://api.minimax.io/anthropic/v1"
        for (id in listOf("MiniMax-M4", "MiniMax-M4-Highspeed", "MiniMax-M3.1-Flash")) {
            for ((level, effort) in listOf(ReasoningLevel.OFF to "low", ReasoningLevel.AUTO to "medium", ReasoningLevel.HIGH to "high")) {
                val body = request(id, level, baseUrl = url)
                assertFalse("$id $level", body.containsKey("thinking"))
                assertEquals("$id $level", effort, body.effort())
            }
            // A "classic" override would send the refused shape.
            assertFalse(request(id, ReasoningLevel.OFF, baseUrl = url, dialect = "classic").containsKey("thinking"))
            assertEquals(ALWAYS_THINKING_MIN_MAX_TOKENS, request(id, ReasoningLevel.OFF, maxTokens = 200, baseUrl = url)["max_tokens"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun `an always-thinking minimax model added by hand still gets its effort`() {
        // Without the reasoning mark the effort was left out, and MiniMax then thinks at max.
        val body = request("MiniMax-M4", ReasoningLevel.LOW, maxTokens = 200, baseUrl = "https://api.minimax.io/anthropic/v1", abilities = emptyList())
        assertEquals("low", body.effort())
        assertFalse(body.containsKey("thinking"))
        assertEquals(ALWAYS_THINKING_MIN_MAX_TOKENS, body["max_tokens"]!!.jsonPrimitive.int)
        // Any other unmarked model says nothing about thinking, as before.
        val plain = request("MiniMax-M3", ReasoningLevel.LOW, maxTokens = 200, baseUrl = "https://api.minimax.io/anthropic/v1", abilities = emptyList())
        assertFalse(plain.containsKey("thinking") || plain.containsKey("output_config"))
        assertEquals(200, plain["max_tokens"]!!.jsonPrimitive.int)
    }

    @Test
    fun `minimax m3 and older keep the classic shape`() {
        assertEquals("disabled", request("MiniMax-M3", ReasoningLevel.OFF, baseUrl = "https://api.minimax.io/anthropic/v1").thinkingType())
        assertEquals("enabled", request("MiniMax-M2.7", ReasoningLevel.HIGH, baseUrl = "https://api.minimax.io/anthropic/v1").thinkingType())
    }

    @Test
    fun `minimax ids are recognised in their usual spellings, and no other model is taken for one`() {
        for (id in listOf("MiniMax-M4", "minimax/minimax-m4", "minimax-m4:free", "MiniMax-M4.5", "MiniMax-M3.1-Flash")) {
            assertEquals(id, false, thinkingCapsFor(id)?.thinkingField)
        }
        for (id in listOf("MiniMax-M3", "MiniMax-M3.1", "MiniMax-M2.7-highspeed", "MiniMax-Text-01", "minimax", "glm-m4", "m4")) {
            assertNull(id, thinkingCapsFor(id))
        }
        assertEquals("a Claude model keeps its own row", claudeCapsFor("claude-opus-5-5"), thinkingCapsFor("claude-opus-5-5"))
    }
}

package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-23 4.8 - `includeHistoryReasoning` defaults to ON, so the defect only bites when a
 * user turns it OFF: DeepSeek rejects a tool-calling request whose assistant turns dropped their
 * `reasoning_content` (HTTP 400), and the app would send it anyway.
 *
 * The rule: honour the switch elsewhere, ignore it on DeepSeek when tools are present.
 */
class DeepSeekReasoningReplayTest {

    @Test
    fun `a deepseek tool turn always replays reasoning, whatever the switch says`() {
        assertTrue(shouldReplayReasoning(configured = false, host = "api.deepseek.com", hasTools = true))
    }

    @Test
    fun `a deepseek turn without tools honours the switch`() {
        assertFalse(shouldReplayReasoning(configured = false, host = "api.deepseek.com", hasTools = false))
    }

    @Test
    fun `another provider with tools honours the switch`() {
        assertFalse(shouldReplayReasoning(configured = false, host = "api.openai.com", hasTools = true))
    }

    @Test
    fun `the switch being on always replays`() {
        assertTrue(shouldReplayReasoning(configured = true, host = "api.openai.com", hasTools = false))
        assertTrue(shouldReplayReasoning(configured = true, host = "api.deepseek.com", hasTools = true))
    }

    @Test
    fun `a deepseek-compatible mirror on another host is not forced`() {
        // Only the canonical host is known to enforce this; a mirror may not.
        assertFalse(shouldReplayReasoning(configured = false, host = "deepseek.example.com", hasTools = true))
    }

    // An omitted reasoning_content on any earlier assistant turn is a 400 on DeepSeek with tools
    // (a reply from another model, thinking off, a Continue); an empty one is accepted.
    @Test
    fun `a deepseek tool request gives a reply without thinking an empty reasoning_content`() {
        val body = buildRequest(baseUrl = "https://api.deepseek.com", withTools = true)
        val assistants = assistantMessages(body)
        assertEquals("", assistants[0]["reasoning_content"]?.jsonPrimitive?.content)
        assertEquals("thought", assistants[1]["reasoning_content"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a deepseek request without tools leaves the field out`() {
        val body = buildRequest(baseUrl = "https://api.deepseek.com", withTools = false)
        assertFalse(assistantMessages(body)[0].containsKey("reasoning_content"))
    }

    @Test
    fun `another provider with tools leaves the field out`() {
        val body = buildRequest(baseUrl = "https://api.openai.com/v1", withTools = true)
        assertFalse(assistantMessages(body)[0].containsKey("reasoning_content"))
    }

    private fun assistantMessages(body: JsonObject): List<JsonObject> =
        body["messages"]!!.jsonArray.map { it.jsonObject }
            .filter { it["role"]?.jsonPrimitive?.content == "assistant" }

    private fun buildRequest(baseUrl: String, withTools: Boolean): JsonObject {
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        )
        method.isAccessible = true
        val tool = Tool(name = "get_current_time", description = "Get the time.", execute = { emptyList() })
        val messages = listOf(
            UIMessage.user("hi"),
            UIMessage.assistant("hello"),
            UIMessage.user("again"),
            UIMessage(
                role = me.rerere.ai.core.MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Reasoning("thought"), UIMessagePart.Text("sure")),
            ),
            UIMessage.user("go on"),
        )
        return method.invoke(
            ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default()),
            messages,
            TextGenerationParams(
                model = Model(modelId = "deepseek-flash", abilities = listOf(ModelAbility.TOOL)),
                tools = if (withTools) listOf(tool) else emptyList(),
            ),
            ProviderSetting.OpenAI(baseUrl = baseUrl),
            false,
        ) as JsonObject
    }
}

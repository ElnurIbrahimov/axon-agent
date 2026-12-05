package me.rerere.ai.logging

import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P0.4 / P2.1.1 - the redacted generation log moved into `:ai`, so its
 * projection now needs `:ai` tests (the app-side test alone no longer covers it for the
 * module coverage ratchet). Two contracts: the useful debugging shape survives, and no
 * credential / message body can leak into the rendered summary.
 */
class AILoggingTest {

    private val sentinel = "AUDITSENTINEL"
    private val apiKey = "sk-live-$sentinel"
    private val headerSecret = "Bearer $sentinel-header"
    private val userText = "my password is $sentinel-user"

    private val provider = ProviderSetting.OpenAI(
        name = "Gateway Corp",
        apiKey = apiKey,
        baseUrl = "https://gateway.internal.example/v1",
    )

    private val model = Model(modelId = "gpt-x", displayName = "GPT X")

    private val params = TextGenerationParams(
        model = model,
        temperature = 0.7f,
        topP = 0.9f,
        maxTokens = 1000,
    )

    private val messages = listOf(
        UIMessage.system("You are a helpful assistant."),
        UIMessage.user(userText),
        UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("plain answer"),
                UIMessagePart.Reasoning("internal reasoning"),
            ),
        ),
    )

    private fun log() = AILogging.generation(
        params = params,
        messages = messages,
        providerSetting = provider,
        stream = true,
        atMillis = 1_700_000_000_000,
    )

    @Test
    fun `generation projects the request onto scalar fields`() {
        val entry = log()
        assertEquals("OpenAI", entry.providerType)
        assertEquals("Gateway Corp", entry.providerName)
        assertEquals("GPT X", entry.modelName)
        assertTrue(entry.stream)
        assertEquals(0.7f, entry.temperature!!, 0.0001f)
        assertEquals(0.9f, entry.topP!!, 0.0001f)
        assertEquals(1000, entry.maxTokens)
        assertEquals("OFF", entry.reasoningLevel)
        assertEquals(3, entry.messageCount)
        // Text(13) + Reasoning(17) counted; plain text of system/user counted too.
        assertTrue("message char count must include text parts", entry.messageChars > 0)
        assertEquals("system=1,user=1,assistant=1", entry.roles)
        assertTrue(entry.toolNames.isEmpty())
        assertFalse(entry.hasSessionId)
        assertEquals(1_700_000_000_000L, entry.atMillis)
    }

    @Test
    fun `summary keeps the debugging shape`() {
        val rendered = log().summaryText()
        assertTrue(rendered.contains("Gateway Corp"))
        assertTrue(rendered.contains("GPT X"))
        assertTrue(rendered.contains("stream=true"))
        assertTrue(rendered.contains("temp=0.7"))
        assertTrue(rendered.contains("topP=0.9"))
        assertTrue(rendered.contains("maxTokens=1000"))
        assertTrue(rendered.contains("messages=3"))
        assertTrue(rendered.contains("roles=system=1,user=1,assistant=1"))
        assertEquals(rendered, log().toString())
    }

    @Test
    fun `rendered summary never carries a credential or message body`() {
        val rendered = log().summaryText() + "\n" + log().toString()
        listOf(apiKey, headerSecret, userText, sentinel).forEach { secret ->
            assertFalse(
                "secret leaked into the AI log: $secret",
                rendered.contains(secret, ignoreCase = true),
            )
        }
        assertFalse(rendered.contains("gateway.internal.example"))
    }
}

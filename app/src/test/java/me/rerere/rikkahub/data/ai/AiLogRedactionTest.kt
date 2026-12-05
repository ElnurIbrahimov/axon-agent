package me.rerere.rikkahub.data.ai

import me.rerere.ai.logging.AILogging

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P0.4 - the developer AI log ring must never be able to hold a credential
 * or a message body.
 *
 * Two independent guards:
 *  1. [AILogging.Generation] structurally has no field capable of carrying a
 *     `ProviderSetting`, `TextGenerationParams` or `UIMessage` (reflection test). Scrubbing
 *     is not the mechanism; absence is.
 *  2. A request loaded with sentinel secrets in every location a provider can hide one
 *     (API key, custom header value, custom body value, user text) renders no sentinel.
 */
class AiLogRedactionTest {

    private val sentinel = "AUDITSENTINEL"
    private val apiKey = "sk-live-$sentinel"
    private val headerSecret = "Bearer $sentinel-header"
    private val bodySecret = "$sentinel-body"
    private val userText = "my password is $sentinel-user"
    private val assistantText = "$sentinel-assistant"

    private val provider = ProviderSetting.OpenAI(
        name = "Gateway Corp",
        apiKey = apiKey,
        baseUrl = "https://gateway.internal.example/v1",
    )

    private val model = Model(
        modelId = "gpt-x",
        displayName = "GPT X",
        customHeaders = listOf(CustomHeader("X-Api-Key", headerSecret)),
    )

    private val params = TextGenerationParams(
        model = model,
        temperature = 0.7f,
        topP = 0.9f,
        maxTokens = 1000,
        customHeaders = listOf(CustomHeader("Authorization", headerSecret)),
        customBody = listOf(CustomBody("api_key", JsonPrimitive(bodySecret))),
    )

    private val messages = listOf(
        UIMessage.system("You are a helpful assistant."),
        UIMessage.user(userText),
        UIMessage.assistant(assistantText),
    )

    private fun log() = AILogging.generation(
        params = params,
        messages = messages,
        providerSetting = provider,
        stream = true,
        atMillis = 1_700_000_000_000,
    )

    @Test
    fun `rendered log carries no credential or message body`() {
        val rendered = log().summaryText() + "\n" + log().toString()
        listOf(apiKey, headerSecret, bodySecret, userText, assistantText, sentinel).forEach { secret ->
            assertFalse("secret leaked into the AI log: $secret", rendered.contains(secret, ignoreCase = true))
        }
        // base URL is not needed for debugging either and can be a personal host.
        assertFalse(rendered.contains("gateway.internal.example"))
    }

    @Test
    fun `rendered log still carries the useful debugging shape`() {
        val rendered = log().summaryText()
        assertTrue(rendered.contains("Gateway Corp"))
        assertTrue(rendered.contains("GPT X"))
        assertTrue(rendered.contains("temp=0.7"))
        assertTrue(rendered.contains("maxTokens=1000"))
        assertTrue(rendered.contains("messages=3"))
        // Header names are diagnostics; values are not.
        assertTrue(rendered.contains("Authorization"))
        assertTrue(rendered.contains("api_key"))
    }

    @Test
    fun `generation log cannot even hold the raw request objects`() {
        val allowedTypes = setOf(
            String::class.java,
            // Non-null scalars compile to primitives; nullable ones to the boxed types.
            java.lang.Boolean.TYPE,
            java.lang.Float.TYPE,
            java.lang.Integer.TYPE,
            java.lang.Long.TYPE,
            java.lang.Boolean::class.java,
            java.lang.Float::class.java,
            java.lang.Integer::class.java,
            java.lang.Long::class.java,
            List::class.java,
        )
        val fields = AILogging.Generation::class.java.declaredFields
            .filterNot { it.isSynthetic }
            .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
        assertTrue("Generation must declare fields", fields.isNotEmpty())
        fields.forEach { field ->
            assertTrue(
                "AILogging.Generation.${field.name} has type ${field.type} which can carry " +
                    "a raw request/credential; keep the log a scalar summary",
                field.type in allowedTypes,
            )
            assertFalse(
                "AILogging.Generation.${field.name} reintroduces a raw request object",
                field.name in setOf("params", "messages", "providerSetting", "wireMessages", "request"),
            )
        }
    }

    @Test
    fun `role histogram and char count are metadata only`() {
        val rendered = log().summaryText()
        assertTrue(rendered.contains("system=1"))
        assertTrue(rendered.contains("user=1"))
        assertTrue(rendered.contains("assistant=1"))
        // char count is the only thing derived from the bodies
        assertEquals(
            messages.sumOf { it.toText().length },
            log().messageChars,
        )
    }
}

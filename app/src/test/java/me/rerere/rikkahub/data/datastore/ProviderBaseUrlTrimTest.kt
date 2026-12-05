package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * A base URL saved with a trailing slash ("https://api.deepseek.com/v1/") gave requests a double
 * slash ("/v1//chat/completions") that some hosts answer with a 404. It is trimmed when settings
 * are read, not when they are saved: trimming on save would make "https://" impossible to type.
 * A path joined to it gets its leading slash at the same time, so the trim cannot glue them.
 */
class ProviderBaseUrlTrimTest {

    @Test
    fun `trailing slashes are dropped from each kind of base URL`() {
        val openAi = ProviderSetting.OpenAI(baseUrl = "https://api.deepseek.com/v1/").withNormalizedEndpoints()
        val google = ProviderSetting.Google(baseUrl = "https://generativelanguage.googleapis.com/v1beta//").withNormalizedEndpoints()
        val claude = ProviderSetting.Claude(baseUrl = "https://api.anthropic.com/v1/").withNormalizedEndpoints()

        assertEquals("https://api.deepseek.com/v1", (openAi as ProviderSetting.OpenAI).baseUrl)
        assertEquals("https://generativelanguage.googleapis.com/v1beta", (google as ProviderSetting.Google).baseUrl)
        assertEquals("https://api.anthropic.com/v1", (claude as ProviderSetting.Claude).baseUrl)
    }

    @Test
    fun `a base URL without a trailing slash and a provider without one are left alone`() {
        val openAi = ProviderSetting.OpenAI(baseUrl = "https://api.deepseek.com/v1")
        assertEquals(openAi, openAi.withNormalizedEndpoints())

        val grok = ProviderSetting.Grok()
        assertSame(grok, grok.withNormalizedEndpoints())
    }

    @Test
    fun `a path saved without its leading slash still joins the trimmed base URL`() {
        // Paths are joined by plain concatenation: "https://host/v1/" + "chat/completions" worked,
        // and the trimmed "https://host/v1" + "chat/completions" would not.
        val openAi = ProviderSetting.OpenAI(
            baseUrl = "https://host.example/v1/",
            chatCompletionsPath = "chat/completions",
            responsesPath = "responses",
            balanceOption = me.rerere.ai.provider.BalanceOption(apiPath = "credits"),
        ).withNormalizedEndpoints() as ProviderSetting.OpenAI
        assertEquals("https://host.example/v1/chat/completions", openAi.baseUrl + openAi.chatCompletionsPath)
        assertEquals("https://host.example/v1/responses", openAi.baseUrl + openAi.responsesPath)
        assertEquals("https://host.example/v1/credits", openAi.baseUrl + openAi.balanceOption.apiPath)

        val claude = ProviderSetting.Claude(
            baseUrl = "https://host.example/v1/",
            balanceOption = me.rerere.ai.provider.BalanceOption(apiPath = "user/balance"),
        ).withNormalizedEndpoints() as ProviderSetting.Claude
        assertEquals("https://host.example/v1/user/balance", claude.baseUrl + claude.balanceOption.apiPath)

        val google = ProviderSetting.Google(
            baseUrl = "https://host.example/v1beta/",
            balanceOption = me.rerere.ai.provider.BalanceOption(apiPath = "balance"),
        ).withNormalizedEndpoints() as ProviderSetting.Google
        assertEquals("https://host.example/v1beta/balance", google.baseUrl + google.balanceOption.apiPath)
    }

    @Test
    fun `a path that already has its leading slash, a full balance URL and a blank path are unchanged`() {
        val openAi = ProviderSetting.OpenAI(
            baseUrl = "https://host.example/v1/",
            chatCompletionsPath = "/chat/completions",
            responsesPath = "",
            balanceOption = me.rerere.ai.provider.BalanceOption(apiPath = "https://billing.example/balance"),
        ).withNormalizedEndpoints() as ProviderSetting.OpenAI

        assertEquals("/chat/completions", openAi.chatCompletionsPath)
        assertEquals("", openAi.responsesPath)
        assertEquals("https://billing.example/balance", openAi.balanceOption.apiPath)

        val untouched = ProviderSetting.OpenAI(baseUrl = "https://host.example/v1")
        assertSame(untouched, untouched.withNormalizedEndpoints())
    }
}

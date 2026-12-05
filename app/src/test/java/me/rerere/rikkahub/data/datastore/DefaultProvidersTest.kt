package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultProvidersTest {
    @Test
    fun `default providers should include vercel ai gateway with expected balance config`() {
        val vercelProviders = DEFAULT_PROVIDERS
            .filterIsInstance<ProviderSetting.OpenAI>()
            .filter { it.name == "Vercel AI Gateway" }

        assertEquals(1, vercelProviders.size)

        val provider = vercelProviders.single()
        assertEquals("https://ai-gateway.vercel.sh/v1", provider.baseUrl)
        assertFalse(provider.enabled)
        assertTrue(provider.builtIn)
        assertTrue(provider.balanceOption.enabled)
        assertEquals("/credits", provider.balanceOption.apiPath)
        assertEquals("balance", provider.balanceOption.resultPath)
    }

    @Test
    fun `opencode zen and go providers ship with expected urls`() {
        val zen = DEFAULT_PROVIDERS.filterIsInstance<ProviderSetting.OpenAI>()
            .single { it.name == "OpenCode Zen" }
        assertEquals("https://opencode.ai/zen/v1", zen.baseUrl)
        assertFalse(zen.enabled)
        assertTrue(zen.builtIn)

        val go = DEFAULT_PROVIDERS.filterIsInstance<ProviderSetting.OpenAI>()
            .single { it.name == "OpenCode Go" }
        assertEquals("https://opencode.ai/zen/go/v1", go.baseUrl)
        assertFalse(go.enabled)
        assertTrue(go.builtIn)
    }

    @Test
    fun `minimax ships once and the moonshot default is disabled`() {
        // Ten-lens 2026-10-11 L2-P1-1 + L2-P2-1: the minimaxi.com MiniMax duplicate was
        // removed and the 月之暗面 entry no longer contradicts the all-disabled policy.
        val minimax = DEFAULT_PROVIDERS.filter { it.name == "MiniMax" }
        assertEquals(1, minimax.size)
        assertTrue(minimax.single().builtIn)
        assertFalse(minimax.single().enabled)

        val moonshot = DEFAULT_PROVIDERS.filter { it.name == "Kimi (Moonshot)" }
        assertEquals(1, moonshot.size)
        assertFalse(moonshot.single().enabled)
    }
}

package me.rerere.rikkahub.data.ai.metadata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * audit-2026-10-23 3.8 - the metadata lookup has three steps: provider-scoped exact, provider-scoped
 * unique suffix, then a GLOBAL exact-id match. The global step is a convenience for pricing (a
 * model id is usually unique enough) but a lie about a CONTEXT WINDOW: a local 8K server that
 * happens to be named `gpt-4o-mini` inherited the cloud entry's ~128K window, so compaction fired
 * at 90% of 128K, the usage meter read ~6%, and the provider rejected the request long before
 * either limit noticed.
 *
 * Budget decisions now pass `allowGlobalFallback = false`; pricing keeps the old behaviour.
 */
class ModelMetadataProviderScopeTest {

    private val cloud = "openai/gpt-4o-mini"

    private fun entries() = mapOf(
        cloud to ModelMetadata(id = "gpt-4o-mini", name = "GPT-4o mini", contextLength = 128_000),
    )

    @Test
    fun `a global match still satisfies a pricing-style lookup`() {
        val hit = ModelMetadataMatcher.find(
            entries = entries(),
            providerKeys = listOf("lmstudio"), // a different provider
            modelId = "gpt-4o-mini",
            allowGlobalFallback = true,
        )
        assertEquals(128_000, hit?.contextLength)
    }

    @Test
    fun `a global match does not hand its window to a same-named local model`() {
        val hit = ModelMetadataMatcher.find(
            entries = entries(),
            providerKeys = listOf("lmstudio"),
            modelId = "gpt-4o-mini",
            allowGlobalFallback = false,
        )
        assertNull("budget lookups must not inherit another provider's window", hit)
    }

    @Test
    fun `a provider-scoped match is still found without the global fallback`() {
        val hit = ModelMetadataMatcher.find(
            entries = entries(),
            providerKeys = listOf("openai"),
            modelId = "gpt-4o-mini",
            allowGlobalFallback = false,
        )
        assertEquals(128_000, hit?.contextLength)
    }

    @Test
    fun `the provider with no metadata gets nothing rather than a guess`() {
        val hit = ModelMetadataMatcher.find(
            entries = entries(),
            providerKeys = emptyList(),
            modelId = "gpt-4o-mini",
            allowGlobalFallback = false,
        )
        assertNull(hit)
    }

    @Test
    fun `an unknown model id finds nothing either way`() {
        assertNull(
            ModelMetadataMatcher.find(entries(), listOf("openai"), "totally-local-model", false),
        )
        assertNull(
            ModelMetadataMatcher.find(entries(), listOf("openai"), "totally-local-model", true),
        )
    }
}

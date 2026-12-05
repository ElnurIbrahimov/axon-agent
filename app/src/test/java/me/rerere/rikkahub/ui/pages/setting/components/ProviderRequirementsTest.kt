package me.rerere.rikkahub.ui.pages.setting.components

import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.ui.components.ui.TagType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderRequirementsTest {
    @Test
    fun `llama cpp provider reports an on-device CPU-only requirement`() {
        val requirements = ProviderRequirement.from(ProviderSetting.LlamaCppLocal())

        assertEquals(1, requirements.size)
        assertEquals(TagType.INFO, requirements.single().severity)
    }

    @Test
    fun `openai provider with a key has no special requirements`() {
        // dig 06 F-11 - the keyless case now reports; with a key set nothing special shows.
        assertTrue(
            ProviderRequirement.from(ProviderSetting.OpenAI(apiKey = "sk-test")).isEmpty(),
        )
    }

    @Test
    fun `enabled cloud provider without a key reports the missing key`() {
        // dig 06 F-11 - the silent-failure state the old card hid.
        val requirements = ProviderRequirement.from(
            ProviderSetting.OpenAI(enabled = true, apiKey = ""),
        )
        assertEquals(1, requirements.size)
        assertEquals(TagType.ERROR, requirements.single().severity)
        assertEquals("API key missing", requirements.single().label)
    }

    @Test
    fun `disabled provider stays quiet even without a key`() {
        assertTrue(
            ProviderRequirement.from(ProviderSetting.OpenAI(enabled = false, apiKey = "")).isEmpty(),
        )
    }

    @Test
    fun `every key parked by the failure registry reports all-keys-failed`() {
        val provider = ProviderSetting.OpenAI(
            id = kotlin.uuid.Uuid.parse("00000000-0000-0000-0000-000000000001"),
            enabled = true,
            apiKey = "key-a key-b",
        )
        // Park via the same registry the roulette uses, keyed by the provider id string.
        me.rerere.ai.util.FailedKeyStore.mark(provider.id.toString(), "key-a", System.currentTimeMillis() + 60_000)
        me.rerere.ai.util.FailedKeyStore.mark(provider.id.toString(), "key-b", System.currentTimeMillis() + 60_000)
        val requirements = ProviderRequirement.from(provider)
        assertEquals(1, requirements.size)
        assertEquals(TagType.WARNING, requirements.single().severity)
        assertEquals("All keys failed", requirements.single().label)
        // And one key still selectable -> quiet.
        me.rerere.ai.util.FailedKeyStore.mark(provider.id.toString(), "key-a", 0L)
        assertTrue(ProviderRequirement.from(provider).isEmpty())
    }
}

package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class OwnerRoundMigrationsTest {

    @Test
    fun `existing assistants get deferred tool loading once, then the owner's choice stands`() {
        val before = Settings(assistants = listOf(Assistant(toolSearchEnabled = false), Assistant(toolSearchEnabled = false)))
        val after = before.withLeanContext()
        assertTrue(after.assistants.all { it.toolSearchEnabled })
        assertTrue(after.leanContextApplied)

        val ownerTurnedItOff = after.copy(assistants = after.assistants.map { it.copy(toolSearchEnabled = false) })
        assertSame(ownerTurnedItOff, ownerTurnedItOff.withLeanContext())
    }

    @Test
    fun `the retired upstream provider is removed once and other providers stay`() {
        val legacy = ProviderSetting.OpenAI(id = LEGACY_UPSTREAM_PROVIDER_ID, name = "legacy")
        val mine = ProviderSetting.OpenAI(id = Uuid.random(), name = "mine")
        val after = Settings(providers = listOf(legacy, mine)).withoutLegacyUpstreamProvider()
        assertEquals(listOf(mine.id), after.providers.map { it.id })
        assertTrue(after.legacyProviderRemoved)
        assertFalse(DEFAULT_PROVIDERS.any { it.id == LEGACY_UPSTREAM_PROVIDER_ID })
    }

    @Test
    fun `retired Chinese inference platforms go unless they hold a key, and no longer ship`() {
        val siliconFlow = Uuid.parse("56a94d29-c88b-41c5-8e09-38a7612d6cf8")
        val volcengine = Uuid.parse("3dfd6f9b-f9d9-417f-80c1-ff8d77184191")
        val unused = ProviderSetting.OpenAI(id = siliconFlow, name = "SiliconFlow")
        val keyed = ProviderSetting.OpenAI(id = volcengine, name = "Volcengine", apiKey = "sk-mine")
        val deepSeek = ProviderSetting.OpenAI(id = Uuid.random(), name = "DeepSeek")
        val after = Settings(providers = listOf(unused, keyed, deepSeek)).withoutLegacyUpstreamProvider()
        assertEquals("a keyed one is the owner's own setup", listOf(volcengine, deepSeek.id), after.providers.map { it.id })
        assertTrue(DEFAULT_PROVIDERS.none { it.id in RETIRED_INFERENCE_PROVIDER_IDS })
        assertTrue("model makers stay", DEFAULT_PROVIDERS.any { it.name == "DeepSeek" } && DEFAULT_PROVIDERS.any { it.name == "MiniMax" })
    }

    @Test
    fun `two MiniMax entries become one, never dropping a keyed one, and the built-in stays gone`() {
        val builtIn = DEFAULT_PROVIDERS.first { it.name == "MiniMax" } as ProviderSetting.Claude
        val mine = ProviderSetting.Claude(id = Uuid.random(), name = "MiniMax", baseUrl = "https://api.minimaxi.com/anthropic/v1", apiKey = "sk")
        val other = ProviderSetting.OpenAI(id = Uuid.random(), name = "OpenAI")

        val keyedMine = Settings(providers = listOf(mine, builtIn, other)).withTidyProviders()
        assertEquals(listOf(mine.id, other.id), keyedMine.providers.map { it.id })
        assertTrue("the re-seed must not bring the built-in back", builtIn.id in keyedMine.deletedBuiltInProviderIds)
        assertTrue(keyedMine.providersTidied)

        val noKeys = Settings(providers = listOf(mine.copy(apiKey = ""), builtIn)).withTidyProviders()
        assertEquals("none keyed: the built-in stays", listOf(builtIn.id), noKeys.providers.map { it.id })
        assertTrue(noKeys.deletedBuiltInProviderIds.isEmpty())

        val bothKeyed = Settings(providers = listOf(builtIn.copy(apiKey = "a"), mine)).withTidyProviders()
        assertEquals(2, bothKeyed.providers.size)
        assertSame("runs once", keyedMine, keyedMine.withTidyProviders())
    }

    @Test
    fun `built-ins with Chinese names read in English, a name the owner typed stays`() {
        val moonshot = Uuid.parse("d6c4d8c6-3f62-4ca9-a6f3-7ade6b15ecc3")
        val zhipu = Uuid.parse("3bc40dc1-b11a-46fa-863b-6306971223be")
        val after = Settings(
            providers = listOf(
                ProviderSetting.OpenAI(id = moonshot, name = "月之暗面"),
                ProviderSetting.OpenAI(id = zhipu, name = "My GLM"),
            ),
        ).withTidyProviders()
        assertEquals(listOf("Kimi (Moonshot)", "My GLM"), after.providers.map { it.name })
        assertTrue(DEFAULT_PROVIDERS.none { p -> p.name.any { it.code in 0x4E00..0x9FFF } })
    }
}

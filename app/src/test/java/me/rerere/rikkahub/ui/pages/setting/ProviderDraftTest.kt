package me.rerere.rikkahub.ui.pages.setting

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ProviderDraftTest {

    private val stored = ProviderSetting.OpenAI(name = "Gateway", apiKey = "k1", baseUrl = "https://a.example/v1")

    @Test
    fun `saving the typed settings keeps the models added meanwhile`() {
        // The settings were typed while models were added on the Models tab.
        val draft = stored.copy(name = "  My gateway ", apiKey = "k2")
        val live = stored.copy(models = listOf(Model(modelId = "m1", displayName = "m1")))

        val saved = providerDraftToSave(draft, live) as ProviderSetting.OpenAI

        assertEquals("My gateway", saved.name)
        assertEquals("k2", saved.apiKey)
        assertEquals(listOf("m1"), saved.models.map { it.modelId })
    }

    @Test
    fun `the model list is fetched again only when the connection changes, not on each model edit`() {
        val withModel = stored.copy(models = listOf(Model(modelId = "m1", displayName = "m1")))

        assertEquals(modelListKey(stored), modelListKey(withModel))
        assertNotEquals(modelListKey(stored), modelListKey(stored.copy(apiKey = "k2")))
    }
}

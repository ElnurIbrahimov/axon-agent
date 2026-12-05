package me.rerere.rikkahub.data.ai

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Translation refuses a turned-off provider, as the chat path does, instead of billing it anyway. */
class TranslationTargetTest {

    private val model = Model(modelId = "translator")

    private fun settingsWith(enabled: Boolean) = Settings().copy(
        providers = listOf(ProviderSetting.OpenAI(name = "Cheap MT", enabled = enabled, models = listOf(model))),
        translateModeId = model.id,
    )

    @Test
    fun `an enabled provider is the translation target`() {
        val (foundModel, provider) = translationTarget(settingsWith(enabled = true))
        assertEquals(model.id, foundModel.id)
        assertEquals("Cheap MT", provider.name)
    }

    @Test
    fun `a turned-off provider is refused by name`() {
        val error = assertThrows(IllegalStateException::class.java) {
            translationTarget(settingsWith(enabled = false))
        }
        assertTrue(error.message!!, error.message!!.contains("\"Cheap MT\" is turned off"))
    }

    @Test
    fun `a missing model is still reported`() {
        val settings = settingsWith(enabled = true).copy(translateModeId = Model(modelId = "gone").id)
        val error = assertThrows(IllegalStateException::class.java) { translationTarget(settings) }
        assertEquals("Translation model not found", error.message)
    }
}

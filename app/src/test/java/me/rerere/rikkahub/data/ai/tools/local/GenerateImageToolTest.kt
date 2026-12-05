package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ImageAspectRatio
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Pure-logic coverage for the image generation tools: aspect-ratio parsing and the
 * settings -> (model, provider) resolution matrix. The execute bodies need an Android
 * Context / live provider and stay covered by the wiring source-scan suite.
 */
class GenerateImageToolTest {

    private val modelId: Uuid = Uuid.random()

    private fun settings(
        withModel: Boolean = true,
        enabled: Boolean = true,
        imageModelId: Uuid? = modelId,
    ): Settings {
        val model = Model(
            id = modelId,
            modelId = "img-model",
            displayName = "img-model",
            type = ModelType.IMAGE,
        )
        val provider = ProviderSetting.OpenAI(
            enabled = enabled,
            models = if (withModel) listOf(model) else emptyList(),
        )
        return Settings(
            providers = listOf(provider),
            imageGenerationModelId = imageModelId ?: Uuid.random(),
        )
    }

    @Test
    fun `aspect ratio parses known spellings`() {
        assertEquals(ImageAspectRatio.SQUARE, parseAspectRatio(null))
        assertEquals(ImageAspectRatio.SQUARE, parseAspectRatio(""))
        assertEquals(ImageAspectRatio.SQUARE, parseAspectRatio("SQUARE"))
        assertEquals(ImageAspectRatio.LANDSCAPE, parseAspectRatio("landscape"))
        assertEquals(ImageAspectRatio.LANDSCAPE, parseAspectRatio("16:9"))
        assertEquals(ImageAspectRatio.PORTRAIT, parseAspectRatio("9:16"))
        assertEquals(ImageAspectRatio.PORTRAIT, parseAspectRatio(" Portrait "))
    }

    @Test
    fun `aspect ratio rejects unknown spellings`() {
        assertEquals(null, parseAspectRatio("wide"))
        assertEquals(null, parseAspectRatio("42:1"))
    }

    @Test
    fun `resolution finds the configured model and enabled provider`() {
        val target = resolveImageGenTarget(settings())
        assertTrue(target is ImageGenTarget.Ready)
        assertEquals("img-model", (target as ImageGenTarget.Ready).model.displayName)
    }

    @Test
    fun `resolution reports a missing model`() {
        val target = resolveImageGenTarget(settings(withModel = false))
        assertEquals(ImageGenTarget.NoModel, target)
    }

    @Test
    fun `resolution reports a missing model id`() {
        val target = resolveImageGenTarget(settings(imageModelId = null))
        assertEquals(ImageGenTarget.NoModel, target)
    }

    @Test
    fun `resolution reports a disabled provider`() {
        val target = resolveImageGenTarget(settings(enabled = false))
        assertTrue(target is ImageGenTarget.Disabled)
    }

    @Test
    fun `error mapping is stable per case`() {
        assertEquals("no_image_model", imageGenTargetError(ImageGenTarget.NoModel).first)
        assertEquals("provider_not_found", imageGenTargetError(ImageGenTarget.NoProvider).first)
        assertEquals(
            "provider_disabled",
            imageGenTargetError(ImageGenTarget.Disabled("OpenAI")).first,
        )
    }
}

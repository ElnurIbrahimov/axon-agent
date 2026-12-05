package me.rerere.rikkahub.data.ai.metadata

import kotlinx.serialization.json.Json
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ModelMetadataApplyTest {

    private val previousRuntime = ModelMetadataRuntime.cache

    @After
    fun restoreRuntime() {
        ModelMetadataRuntime.cache = previousRuntime
    }

    private val flashMeta = ModelMetadata(
        id = "deepseek-v4-flash",
        contextLength = 1_000_000,
        inputPricePerMTok = 0.15,
        outputPricePerMTok = 0.6,
        cachedReadPricePerMTok = 0.003,
    )

    @Test
    fun `fills only missing fields`() {
        val model = Model(
            modelId = "deepseek-v4-flash",
            contextLength = 128_000,
            pricePromptPerToken = 1e-6,
        )
        val out = model.withMetadata(flashMeta)

        assertEquals(128_000, out.contextLength)                       // existing wins
        assertEquals(1e-6, out.pricePromptPerToken!!, 1e-12)           // OpenRouter/user wins
        assertEquals(0.6 / 1_000_000, out.priceCompletionPerToken!!, 1e-12)
        assertEquals(0.003 / 1_000_000, out.priceCachedPromptPerToken!!, 1e-12)
    }

    @Test
    fun `null metadata returns the receiver unchanged`() {
        val model = Model(modelId = "unknown-model")
        assertEquals(model, model.withMetadata(null))
    }

    @Test
    fun `settings lookup resolves through the owning provider`() {
        val model = Model(modelId = "deepseek-v4-flash")
        val provider = ProviderSetting.OpenAI(name = "DeepSeek", models = listOf(model))
        val settings = Settings(providers = listOf(provider))
        ModelMetadataRuntime.cache = ModelMetadataCache(
            fetchedAt = 1L,
            entries = mapOf("deepseek/deepseek-v4-flash" to flashMeta),
        )

        val hit = settings.metadataFor(model)
        assertNotNull(hit)
        assertEquals(1_000_000, hit!!.contextLength)
    }

    @Test
    fun `withMetadataFor applies provider-scoped metadata on import`() {
        val model = Model(modelId = "deepseek-v4-flash")
        val provider = ProviderSetting.OpenAI(name = "DeepSeek", models = listOf(model))
        ModelMetadataRuntime.cache = ModelMetadataCache(
            fetchedAt = 1L,
            entries = mapOf("deepseek/deepseek-v4-flash" to flashMeta),
        )

        val out = model.withMetadataFor(provider)
        assertEquals(1_000_000, out.contextLength)
        assertEquals(0.15 / 1_000_000, out.pricePromptPerToken!!, 1e-12)
    }

    @Test
    fun `legacy model json without the cache price decodes`() {
        val legacy = """{"modelId":"gpt-5.6","displayName":"GPT-5.6"}"""
        val model = Json.decodeFromString(Model.serializer(), legacy)
        assertEquals("gpt-5.6", model.modelId)
        assertNull(model.priceCachedPromptPerToken)
        assertNull(model.contextLength)
    }

    @Test
    fun `badge formats context and prices`() {
        val full = Model(
            modelId = "m",
            contextLength = 1_000_000,
            pricePromptPerToken = 0.15 / 1_000_000,
            priceCompletionPerToken = 0.6 / 1_000_000,
        )
        assertEquals("1M ctx  \u00b7  $0.15/M in  \u00b7  $0.6/M out", formatModelMetadataBadge(full))

        val contextOnly = Model(modelId = "m", contextLength = 200_000)
        assertEquals("200K ctx", formatModelMetadataBadge(contextOnly))

        val priceOnly = Model(modelId = "m", pricePromptPerToken = 5.0 / 1_000_000)
        assertEquals("$5/M in", formatModelMetadataBadge(priceOnly))

        assertNull(formatModelMetadataBadge(Model(modelId = "m")))
    }

    @Test
    fun `fills capabilities from metadata when the model has none`() {
        // dig 06 F-01 - tool_call/reasoning/attachment were projected away; an unmatched
        // model ended with abilities = [] even though models.dev knew the answers.
        val meta = ModelMetadata(
            id = "llama-x",
            supportsTools = true,
            supportsReasoning = false,
            supportsAttachment = true,
        )
        val bare = Model(modelId = "llama-x")
        val out = bare.withMetadata(meta)
        assertEquals(
            listOf(me.rerere.ai.provider.ModelAbility.TOOL),
            out.abilities,
        )
        assertEquals(
            listOf(me.rerere.ai.provider.Modality.TEXT, me.rerere.ai.provider.Modality.IMAGE),
            out.inputModalities,
        )
    }

    @Test
    fun `existing capabilities are never overridden by metadata`() {
        val meta = ModelMetadata(id = "m", supportsTools = true, supportsReasoning = true)
        val rich = Model(
            modelId = "m",
            abilities = listOf(me.rerere.ai.provider.ModelAbility.REASONING),
            inputModalities = listOf(me.rerere.ai.provider.Modality.TEXT),
        )
        val out = rich.withMetadata(meta)
        assertEquals(listOf(me.rerere.ai.provider.ModelAbility.REASONING), out.abilities)
        assertEquals(listOf(me.rerere.ai.provider.Modality.TEXT), out.inputModalities)
    }
}

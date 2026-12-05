package me.rerere.rikkahub.service

import java.io.File
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wire-up round - embedding-model resolution: Auto resolves to the first EMBEDDING-type
 * model of an enabled provider; nothing usable resolves to null (semantic path off).
 */
class EmbeddingResolutionTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `auto resolves to null without providers`() {
        assertNull(resolveEmbeddingModel(Settings.dummy()))
    }

    private val gemini = me.rerere.ai.provider.Model(
        modelId = "gemini-embedding-001",
        type = me.rerere.ai.provider.ModelType.EMBEDDING,
    )

    private fun withGoogle(vertex: Boolean = false, pick: Boolean = true): Settings {
        val google = me.rerere.ai.provider.ProviderSetting.Google(apiKey = "k", models = listOf(gemini), vertexAI = vertex)
        val base = Settings.dummy().copy(providers = listOf(google))
        return if (pick) base.copy(embeddingModelId = gemini.id) else base
    }

    @Test
    fun `a Gemini embedding model the owner picked under the Google provider resolves`() {
        // It used to resolve to null: recall stayed on keywords with nothing saying so.
        assertEquals(gemini.id, resolveEmbeddingModel(withGoogle())?.id)
    }

    @Test
    fun `Auto never picks a Gemini model by itself, and Vertex cannot embed here`() {
        assertNull(resolveEmbeddingModel(withGoogle(pick = false)))
        assertNull(resolveEmbeddingModel(withGoogle(vertex = true)))
        val openAiModel = me.rerere.ai.provider.Model(modelId = "text-embedding-3-small", type = me.rerere.ai.provider.ModelType.EMBEDDING)
        val openAi = me.rerere.ai.provider.ProviderSetting.OpenAI(apiKey = "k", models = listOf(openAiModel))
        assertEquals(openAiModel.id, resolveEmbeddingModel(Settings.dummy().copy(providers = listOf(openAi)))?.id)
    }

    @Test
    fun `the memory page learns of a failing embedding call and of the next one that works`() {
        val health = me.rerere.rikkahub.data.ai.memory.EmbeddingHealth
        health.failed(IllegalStateException("Failed to generate embedding: 400 API key not valid"))
        assertTrue(health.lastFailure.value.orEmpty().contains("400 API key not valid"))
        health.succeeded()
        assertNull(health.lastFailure.value)
    }

    @Test
    fun `resolver prefers the explicit id then falls back to an enabled embedding model`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatSupportFunctions.kt").readText().replace("\r\n", "\n") + 
            repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        val funStart = src.indexOf("internal fun resolveEmbeddingModel")
        assertTrue("resolver present", funStart >= 0)
        val body = src.substring(funStart, (funStart + 1600).coerceAtMost(src.length))
        assertTrue("explicit configured id tried first", body.contains("settings.findModelById(settings.embeddingModelId)?.usable()?.let { return it }"))
        assertTrue("auto filters EMBEDDING type", body.contains("it.type == me.rerere.ai.provider.ModelType.EMBEDDING"))
        assertTrue("auto filters enabled providers", body.contains("filter { it.enabled }"))
        assertTrue("Auto sentinel never resolves", body.contains("if (id == DEFAULT_AUTO_MODEL_ID) return null"))
    }
}

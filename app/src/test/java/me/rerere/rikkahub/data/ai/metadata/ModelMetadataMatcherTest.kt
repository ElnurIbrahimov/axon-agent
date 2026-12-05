package me.rerere.rikkahub.data.ai.metadata

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelMetadataMatcherTest {

    private val fixture = Json.parseToJsonElement("""{
  "deepseek": {
    "models": {
      "deepseek-v4-flash": {"name":"DeepSeek V4 Flash","limit":{"context":1000000,"output":393216},"cost":{"input":0.15,"output":0.6,"cache_read":0.003},"release_date":"2026-09-10"},
      "deepseek-v4-pro": {"name":"DeepSeek V4 Pro","limit":{"context":500000},"cost":{"input":0.435,"output":0.87}}
    }
  },
  "anthropic": {
    "models": {
      "claude-opus-4-5": {"name":"Claude Opus 4.5","limit":{"context":200000,"output":64000},"cost":{"input":5,"output":25,"cache_read":0.5}},
      "claude-opus-4-5-20251101": {"name":"Claude Opus 4.5 (dated)"}
    }
  },
  "google": {
    "models": {
      "gemini-2.5-flash": {"name":"Gemini 2.5 Flash"}
    }
  }
}""")

    private val entries: Map<String, ModelMetadata> =
        ModelsDevClient.project(fixture, setOf("deepseek", "anthropic", "google"))

    @Test
    fun `normalization strips vendor prefixes and case and joins dots`() {
        assertEquals("deepseek-v4-flash", ModelMetadataMatcher.normalize("DeepSeek-V4.Flash"))
        assertEquals("gemini-2-5-flash", ModelMetadataMatcher.normalize("google/gemini-2.5-flash"))
    }

    @Test
    fun `provider-scoped exact match wins`() {
        val hit = ModelMetadataMatcher.find(entries, listOf("deepseek"), "DeepSeek-V4-Flash")
        assertEquals("deepseek-v4-flash", hit?.id)
    }

    @Test
    fun `scoped suffix match finds dated ids`() {
        val hit = ModelMetadataMatcher.find(entries, listOf("anthropic"), "opus-4-5")
        assertEquals("claude-opus-4-5", hit?.id)
    }

    @Test
    fun `global unique fallback works when scope is empty`() {
        val hit = ModelMetadataMatcher.find(entries, emptyList(), "gemini-2.5-flash")
        assertEquals("gemini-2.5-flash", hit?.id)
    }

    @Test
    fun `unknown ids and ambiguous globals resolve to null`() {
        assertNull(ModelMetadataMatcher.find(entries, listOf("deepseek"), "totally-unknown"))
        val duplicated = entries + mapOf(
            "anthropic/other-shadow" to ModelMetadata(id = "deepseek-v4-flash", name = "shadow"),
        )
        assertNull(ModelMetadataMatcher.find(duplicated, emptyList(), "deepseek-v4-flash"))
    }
}

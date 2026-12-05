package me.rerere.rikkahub.data.ai.metadata

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsDevClientTest {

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

    @Test
    fun `project keeps only the requested providers`() {
        val entries = ModelsDevClient.project(fixture, setOf("deepseek"))
        assertEquals(2, entries.size)
        assertTrue(entries.containsKey("deepseek/deepseek-v4-flash"))
        assertTrue(entries.none { it.key.startsWith("anthropic/") })
    }

    @Test
    fun `project maps limit and cost fields`() {
        val entry = ModelsDevClient.project(fixture, setOf("deepseek"))
            .getValue("deepseek/deepseek-v4-flash")
        assertEquals(1_000_000, entry.contextLength)
        assertEquals(393_216, entry.maxOutputTokens)
        assertEquals(0.15, entry.inputPricePerMTok!!, 1e-9)
        assertEquals(0.6, entry.outputPricePerMTok!!, 1e-9)
        assertEquals(0.003, entry.cachedReadPricePerMTok!!, 1e-9)
        assertEquals("2026-09-10", entry.releaseDate)
    }

    @Test
    fun `missing fields stay null instead of failing`() {
        val entry = ModelsDevClient.project(fixture, setOf("google"))
            .getValue("google/gemini-2.5-flash")
        assertEquals("Gemini 2.5 Flash", entry.name)
        assertNull(entry.contextLength)
        assertNull(entry.inputPricePerMTok)
        assertNull(entry.releaseDate)
    }

    @Test
    fun `unknown provider key yields nothing and non-object roots are tolerated`() {
        assertTrue(ModelsDevClient.project(fixture, setOf("nope")).isEmpty())
        assertTrue(ModelsDevClient.project(Json.parseToJsonElement("[1,2,3]"), setOf("deepseek")).isEmpty())
    }

    @Test
    fun `provider map resolves names to verified keys`() {
        assertEquals(listOf("deepseek"), ModelsDevProviderMap.keysFor("DeepSeek"))
        assertEquals(listOf("google", "google-vertex"), ModelsDevProviderMap.keysFor("Google Gemini"))
        assertEquals(listOf("openai"), ModelsDevProviderMap.keysFor("ChatGPT subscription"))
        assertEquals(listOf("moonshotai", "moonshotai-cn"), ModelsDevProviderMap.keysFor("Moonshot Kimi"))
        // Ten-lens 2026-10-11 L2-F1 - CN display names resolve via the alias table.
        assertEquals(listOf("moonshotai", "moonshotai-cn"), ModelsDevProviderMap.keysFor("月之暗面"))
        assertEquals(listOf("alibaba", "alibaba-cn"), ModelsDevProviderMap.keysFor("阿里云百炼"))
        assertEquals(listOf("siliconflow", "siliconflow-cn"), ModelsDevProviderMap.keysFor("硅基流动"))
        assertEquals(listOf("zhipuai", "zai"), ModelsDevProviderMap.keysFor("智谱AI开放平台"))
        assertTrue(ModelsDevProviderMap.keysFor("My Local Server").isEmpty())
        assertEquals(
            setOf("deepseek", "anthropic"),
            ModelsDevProviderMap.keysForProviders(listOf("DeepSeek", "Claude", "My Local Server")),
        )
    }

    @Test
    fun `user agent tracks the build version`() {
        // deep-10 10-F5 - the outbound UA used to be hardcoded to a stale "2.5".
        assertTrue(
            ModelsDevClient.USER_AGENT.endsWith(me.rerere.rikkahub.BuildConfig.VERSION_NAME),
        )
        assertTrue(ModelsDevClient.USER_AGENT.startsWith("AxonAgent/"))
    }
}

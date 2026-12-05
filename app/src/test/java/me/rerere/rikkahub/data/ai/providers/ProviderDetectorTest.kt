package me.rerere.rikkahub.data.ai.providers

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.DEFAULT_PROVIDERS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderDetectorTest {

    private val services = ProviderDetector.servicesFrom(DEFAULT_PROVIDERS)

    @Test
    fun `a Zhipu-shaped key is never taken for an address`() {
        // <32 hex>.<16 letters> passed as a hostname and was "probed": a DNS lookup of the key.
        val key = "0123456789abcdef0123456789abcdef.abcdefghijklmnop"
        org.junit.Assert.assertFalse(ProviderDetector.looksLikeAddress(key))
        org.junit.Assert.assertTrue(ProviderDetector.looksLikeAddress("api.example.com"))
    }

    @Test
    fun `documented prefixes name their service and a plain sk key names none`() {
        assertEquals("Anthropic", ProviderDetector.serviceNameForKey("sk-ant-api03-abc"))
        assertEquals("OpenRouter", ProviderDetector.serviceNameForKey("sk-or-v1-abc"))
        assertEquals("OpenAI", ProviderDetector.serviceNameForKey("sk-proj-abc"))
        assertEquals("Groq", ProviderDetector.serviceNameForKey("  gsk_abc  "))
        assertEquals("Gemini", ProviderDetector.serviceNameForKey("AIzaSyAbc"))
        assertNull(ProviderDetector.serviceNameForKey("sk-abc123"))
        assertNull(ProviderDetector.serviceNameForKey("whatever"))
    }

    @Test
    fun `every prefix service is a shipped provider the sheet can connect`() {
        val keys = listOf(
            "sk-ant-x", "sk-or-x", "sk-proj-x", "sk-svcacct-x", "gsk_x", "xai-x",
            "AIzax", "csk-x", "nvapi-x", "hf_x", "pplx-x",
        )
        keys.forEach { key ->
            val name = ProviderDetector.serviceNameForKey(key)
            assertNotNull("no service for $key", name)
            assertTrue("$name is not a shipped service", services.any { it.name == name })
        }
    }

    @Test
    fun `pasted addresses become base addresses on the same host`() {
        assertEquals(
            listOf("https://api.example.com", "https://api.example.com/v1"),
            ProviderDetector.candidateBaseUrls("api.example.com/"),
        )
        assertEquals(listOf("https://x.example.com/v1"), ProviderDetector.candidateBaseUrls("https://x.example.com/v1/chat/completions"))
        assertEquals(listOf("https://gw.example.com/anthropic/v1"), ProviderDetector.candidateBaseUrls("gw.example.com/anthropic/v1/messages"))
        assertEquals(
            listOf("https://generativelanguage.googleapis.com/v1beta"),
            ProviderDetector.candidateBaseUrls("generativelanguage.googleapis.com/v1beta"),
        )
        assertEquals(
            listOf("http://localhost:11434", "http://localhost:11434/v1"),
            ProviderDetector.candidateBaseUrls("http://localhost:11434"),
        )
        assertEquals(emptyList<String>(), ProviderDetector.candidateBaseUrls("not an address"))
        assertEquals(emptyList<String>(), ProviderDetector.candidateBaseUrls("sk-abc123"))
    }

    @Test
    fun `addresses and keys are told apart`() {
        listOf("api.groq.com", "https://x.example.com/v1", "192.168.1.5:1234", "localhost:11434").forEach {
            assertTrue(it, ProviderDetector.looksLikeAddress(it))
        }
        listOf("sk-abc123", "gsk_abc", "AIzaSyAbc", "nvapi-abc", "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2lnbmF0dXJl", "").forEach {
            assertFalse(it, ProviderDetector.looksLikeAddress(it))
        }
    }

    @Test
    fun `a catalogued host fills its built-in row and tries its official path`() {
        val groq = DEFAULT_PROVIDERS.first { it.name == "Groq" }
        val plan = ProviderDetector.planForAddress("api.groq.com", services)!!
        assertEquals("Groq", plan.name)
        assertEquals(groq.id, plan.builtInId)
        assertEquals(listOf(ApiFormat.OPENAI), plan.formats)
        assertTrue(plan.bases.toString(), "https://api.groq.com/openai/v1" in plan.bases)
        assertTrue(plan.bases.all { ProviderDetector.hostOf(it) == "api.groq.com" })
    }

    @Test
    fun `two services on one host are told apart by their path`() {
        // OpenCode Zen and OpenCode Go both live on opencode.ai: a Go address used to fill the Zen row.
        val zen = DEFAULT_PROVIDERS.first { (it as? ProviderSetting.OpenAI)?.baseUrl == "https://opencode.ai/zen/v1" }
        val go = DEFAULT_PROVIDERS.first { (it as? ProviderSetting.OpenAI)?.baseUrl == "https://opencode.ai/zen/go/v1" }

        assertEquals(go.id, ProviderDetector.planForAddress("https://opencode.ai/zen/go/v1", services)!!.builtInId)
        assertEquals(zen.id, ProviderDetector.planForAddress("https://opencode.ai/zen/v1", services)!!.builtInId)
        // An address on that host that matches neither becomes a row of its own.
        assertNull(ProviderDetector.planForAddress("https://opencode.ai/other/v1", services)!!.builtInId)
    }

    @Test
    fun `an unknown host is tried in all three formats on that host only`() {
        val plan = ProviderDetector.planForAddress("my.gateway.dev/v1", services)!!
        assertEquals("Gateway", plan.name)
        assertNull(plan.builtInId)
        assertEquals(ApiFormat.entries.toList(), plan.formats)
        assertEquals(listOf("https://my.gateway.dev/v1"), plan.bases)
        assertNull(ProviderDetector.planForAddress("sk-abc", services))
    }

    @Test
    fun `a known service is asked only at its official address`() {
        val anthropic = services.first { it.name == "Anthropic" }
        val plan = ProviderDetector.planFor(anthropic)
        assertEquals(listOf("https://api.anthropic.com/v1"), plan.bases)
        assertEquals(listOf(ApiFormat.ANTHROPIC), plan.formats)
    }

    @Test
    fun `filling a built-in keeps its address and options and adds only new models`() {
        val xai = ProviderSetting.OpenAI(
            name = "xAI",
            baseUrl = "https://api.x.ai/v1",
            useResponseApi = true,
            enabled = false,
            models = listOf(Model(modelId = "grok-4")),
        )
        val probed = ProviderSetting.OpenAI(id = xai.id, name = "xAI", baseUrl = "https://api.x.ai/v1", apiKey = "xai-k")
        val saved = ProviderDetector.entryToSave(
            probed, xai, " xai-k ", listOf(Model(modelId = "grok-4"), Model(modelId = "grok-4-fast")),
        ) as ProviderSetting.OpenAI
        assertTrue(saved.enabled)
        assertTrue(saved.useResponseApi)
        assertEquals("xai-k", saved.apiKey)
        assertEquals("https://api.x.ai/v1", saved.baseUrl)
        assertEquals(listOf("grok-4", "grok-4-fast"), saved.models.map { it.modelId })
    }

    @Test
    fun `a new server is saved as probed with the ticked models`() {
        val probed = ProviderSetting.Claude(name = "Gateway", baseUrl = "https://my.gateway.dev/v1", apiKey = "k", enabled = false)
        val saved = ProviderDetector.entryToSave(probed, null, "k", listOf(Model(modelId = "m1")))
        assertTrue(saved is ProviderSetting.Claude)
        assertTrue(saved.enabled)
        assertEquals(listOf("m1"), saved.models.map { it.modelId })
    }

    @Test
    fun `probe status codes read as present, refused or absent`() {
        val openAi = """{"object":"list","data":[{"id":"m1"}]}"""
        val gemini = """{"models":[{"name":"models/gemini-2.5-flash"}]}"""
        assertEquals(ProbeOutcome.OK, classify(200, openAi))
        assertEquals(ProbeOutcome.OK, classify(200, gemini))
        assertEquals(ProbeOutcome.ABSENT, classify(200, "<!doctype html><html>models</html>"))
        assertEquals(ProbeOutcome.ABSENT, classify(204, ""))
        assertEquals(ProbeOutcome.KEY_REFUSED, classify(401, ""))
        assertEquals(ProbeOutcome.KEY_REFUSED, classify(403, ""))
        assertEquals(ProbeOutcome.ABSENT, classify(404, ""))
        assertEquals(ProbeOutcome.ABSENT, classify(405, ""))
        assertEquals(ProbeOutcome.ABSENT, classify(500, ""))
    }

    @Test
    fun `shipped provider ids are unique`() {
        val ids = DEFAULT_PROVIDERS.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
    }
}

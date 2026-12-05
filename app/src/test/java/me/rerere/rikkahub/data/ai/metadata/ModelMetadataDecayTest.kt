package me.rerere.rikkahub.data.ai.metadata

import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files

/**
 * models.dev metadata used to decay: the api.json read was capped at 8 MB (it is 6.8 MB and
 * growing), prices were copied onto a model only when it was added, and eleven seeded providers
 * mapped to no models.dev section at all.
 */
class ModelMetadataDecayTest {

    private val previousRuntime = ModelMetadataRuntime.cache

    @After
    fun restoreRuntime() {
        ModelMetadataRuntime.cache = previousRuntime
    }

    private val old = ModelMetadata(
        id = "deepseek-flash",
        inputPricePerMTok = 0.15,
        outputPricePerMTok = 0.6,
        cachedReadPricePerMTok = 0.003,
    )
    private val new = old.copy(inputPricePerMTok = 0.2, outputPricePerMTok = 0.8, cachedReadPricePerMTok = 0.004)

    @Test
    fun `an api json past the old 8 MB cap still parses`() = runBlocking {
        val pad = "x".repeat(9 * 1024 * 1024)
        val body = """{"deepseek":{"models":{"deepseek-flash":{"name":"DeepSeek Flash","limit":{"context":1048576}}}},"pad":"$pad"}"""
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val entries = ModelsDevClient(httpClient = client).fetch(setOf("deepseek"))
        assertEquals(1_048_576, entries.getValue("deepseek/deepseek-flash").contextLength)
    }

    @Test
    fun `seeded providers map to their models dev sections`() {
        assertEquals(listOf("opencode"), ModelsDevProviderMap.keysFor("OpenCode Zen"))
        assertEquals(listOf("opencode-go"), ModelsDevProviderMap.keysFor("OpenCode Go"))
        assertEquals(listOf("xiaomi"), ModelsDevProviderMap.keysFor("MIMO"))
        assertEquals(listOf("fireworks-ai"), ModelsDevProviderMap.keysFor("Fireworks"))
        assertEquals(listOf("deepinfra"), ModelsDevProviderMap.keysFor("DeepInfra"))
        assertEquals(listOf("huggingface"), ModelsDevProviderMap.keysFor("Hugging Face"))
        assertEquals(listOf("vercel"), ModelsDevProviderMap.keysFor("Vercel AI Gateway"))
        assertEquals(listOf("stepfun"), ModelsDevProviderMap.keysFor("StepFun"))
        assertEquals(listOf("cohere"), ModelsDevProviderMap.keysFor("Cohere"))
        assertEquals(listOf("sambanova"), ModelsDevProviderMap.keysFor("SambaNova"))
        assertEquals(listOf("nebius"), ModelsDevProviderMap.keysFor("Nebius"))
    }

    @Test
    fun `a price the last snapshot set follows the new snapshot`() {
        val imported = Model(modelId = "deepseek-flash").withMetadata(old)
        val out = imported.withRefreshedPrices(previous = old, latest = new)
        assertEquals(0.2 / 1_000_000, out.pricePromptPerToken!!, 1e-15)
        assertEquals(0.8 / 1_000_000, out.priceCompletionPerToken!!, 1e-15)
        assertEquals(0.004 / 1_000_000, out.priceCachedPromptPerToken!!, 1e-15)
    }

    @Test
    fun `a model added before models dev knew it gets its price`() {
        val out = Model(modelId = "deepseek-flash").withRefreshedPrices(previous = null, latest = new)
        assertEquals(0.2 / 1_000_000, out.pricePromptPerToken!!, 1e-15)
    }

    @Test
    fun `a price from anywhere else is kept`() {
        val custom = Model(modelId = "deepseek-flash", pricePromptPerToken = 1e-6)
        val out = custom.withRefreshedPrices(previous = old, latest = new)
        assertEquals(1e-6, out.pricePromptPerToken!!, 1e-15)
        assertEquals(0.8 / 1_000_000, out.priceCompletionPerToken!!, 1e-15)
    }

    @Test
    fun `a refresh reprices the stored models of the owning provider`() {
        val model = Model(modelId = "deepseek-flash")
        val settings = Settings(providers = listOf(ProviderSetting.OpenAI(name = "DeepSeek", models = listOf(model))))
        val latest = ModelMetadataCache(fetchedAt = 2L, entries = mapOf("deepseek/deepseek-flash" to new))
        val out = settings.withRefreshedModelPrices(ModelMetadataCache.EMPTY, latest)
        val stored = out.providers.single().models.single()
        assertEquals(model.id, stored.id)
        assertEquals(0.2 / 1_000_000, stored.pricePromptPerToken!!, 1e-15)
    }

    @Test
    fun `the store hands the replaced snapshot to the reprice hook`() = runBlocking {
        val seen = mutableListOf<Pair<ModelMetadataCache, ModelMetadataCache>>()
        var answer = mapOf("deepseek/deepseek-flash" to old)
        val file = Files.createTempDirectory("model-meta").resolve("metadata.json").toFile()
        val store = ModelMetadataStore(
            client = { answer },
            file = file,
            onRefreshed = { previous, latest -> seen += previous to latest },
        )
        store.refresh(listOf("DeepSeek"))
        answer = mapOf("deepseek/deepseek-flash" to new)
        store.refresh(listOf("DeepSeek"))
        assertEquals(2, seen.size)
        assertEquals(old, seen[1].first.entries.values.single())
        assertEquals(new, seen[1].second.entries.values.single())
    }
}

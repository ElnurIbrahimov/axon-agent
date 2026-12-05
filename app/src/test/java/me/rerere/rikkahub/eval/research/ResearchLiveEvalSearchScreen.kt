package me.rerere.rikkahub.eval.research

import android.app.Application
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.research.DeepResearchEngine
import me.rerere.rikkahub.data.ai.research.ResearchSource
import me.rerere.rikkahub.data.ai.research.SEARCH_READ_PAGES
import me.rerere.rikkahub.data.ai.research.completeViaProvider
import me.rerere.rikkahub.data.ai.research.parseScreenPicks
import me.rerere.rikkahub.data.ai.research.screenPrompt
import me.rerere.rikkahub.data.datastore.Settings
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

/**
 * Model screens before reading, measured on the bench's recorded searches (no web access): does
 * one of the pages that would be read contain the question's gold answer?
 * - [screen]: search_web's 4 reads, engine order vs a screen's picks (measured worse, 2026-11-10:
 *   19 of 29 vs 25, so search_web reads engine order).
 * - [researchScreen]: standard Research's 10 reads from all of a question's recorded results,
 *   the trust ranking vs the screen over the top 40 that Research runs.
 * Runs only with -PresearchEval (the name matches the bench's exclusion), with the bench's model.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ResearchLiveEvalSearchScreen {

    private val json = Json { ignoreUnknownKeys = true }

    private fun prop(key: String): String? = System.getProperty("research.eval.$key")?.trim()?.takeIf { it.isNotEmpty() }

    private fun normalized(text: String) = text.lowercase().replace(Regex("\\s+"), " ")

    private fun benchSettings(): Settings {
        val baseUrl = prop("baseUrl") ?: error("research.eval.baseUrl is not set")
        val model = Model(modelId = prop("model") ?: error("research.eval.model is not set"), displayName = "bench")
        return Settings().copy(
            providers = listOf(ProviderSetting.OpenAI(name = "bench", apiKey = prop("apiKey") ?: error("no key"), baseUrl = baseUrl, models = listOf(model))),
            chatModelId = model.id,
            fastModelId = model.id,
        )
    }

    private fun providers() = ProviderManager(OkHttpClient.Builder().readTimeout(120, TimeUnit.SECONDS).build(), RuntimeEnvironment.getApplication())

    private val corpus get() = Paths.get(prop("dir") ?: DEFAULT_BENCH_DIR).resolve("corpus")

    /** id -> (question, gold answer) for the FRAMES and Seal-0 questions with a short answer. */
    private fun gold(): Map<String, Pair<String, String>> = listOf("frames20.jsonl", "seal0_20.jsonl").flatMap { file ->
        javaClass.classLoader!!.getResourceAsStream("research-eval/$file")!!.bufferedReader().readLines()
            .filter { it.isNotBlank() }
            .map { json.parseToJsonElement(it).jsonObject }
            .mapNotNull { o ->
                o["answer"]?.jsonPrimitive?.content?.let { o.getValue("id").jsonPrimitive.content to (o.getValue("question").jsonPrimitive.content to it) }
            }
    }.filter { (_, qa) -> qa.second.length in 2..40 }.toMap()

    private fun searchesOf(folder: java.nio.file.Path): Map<String, List<ResearchSource>> = json.decodeFromString(
        MapSerializer(String.serializer(), ListSerializer(ResearchSource.serializer())),
        Files.readString(folder.resolve("searches.json")),
    )

    private fun pagesOf(folder: java.nio.file.Path): Map<String, ResearchSource> = json.decodeFromString(
        MapSerializer(String.serializer(), ResearchSource.serializer()),
        Files.readString(folder.resolve("pages.json")),
    )

    /** search_web's screening prompt as it was: the question-wide screen over titles, sites and snippets. */
    private fun searchScreenPrompt(query: String, items: List<JsonObject>, pick: Int): String {
        val candidates = items.mapIndexed { index, item ->
            val url = (item["url"] as? JsonPrimitive)?.content.orEmpty()
            ResearchSource(
                id = index.toString(),
                title = (item["title"] as? JsonPrimitive)?.content.orEmpty(),
                url = url,
                domain = runCatching { java.net.URI(url).host }.getOrNull().orEmpty().removePrefix("www."),
                text = (item["text"] as? JsonPrimitive)?.content,
            )
        }
        return screenPrompt(query, null, candidates, pick)
    }

    @Test
    fun screen() = runBlocking {
        val settings = benchSettings()
        val providers = providers()
        val dir = corpus
        val maxSearches = prop("screenSearches")?.toIntOrNull() ?: 60
        val gold = gold().mapValues { it.value.second }

        var answerable = 0
        var engineHits = 0
        var screenHits = 0
        for ((id, answer) in gold) {
            if (answerable >= maxSearches) break
            val folder = dir.resolve(id)
            if (!Files.exists(folder.resolve("searches.json"))) continue
            val searches = searchesOf(folder)
            val pages = pagesOf(folder)
            val needle = normalized(answer)
            fun holds(source: ResearchSource) = normalized(pages[source.url]?.text ?: source.text.orEmpty()).contains(needle)
            for ((key, results) in searches) {
                if (answerable >= maxSearches) break
                val query = key.substringBefore('|')
                if (results.size <= SEARCH_READ_PAGES || results.none(::holds)) continue
                answerable++
                if (results.take(SEARCH_READ_PAGES).any(::holds)) engineHits++
                val items = results.map { source ->
                    JsonObject(mapOf("title" to JsonPrimitive(source.title), "url" to JsonPrimitive(source.url), "text" to JsonPrimitive(source.text.orEmpty())))
                }
                val raw = completeViaProvider(
                    providers, settings, searchScreenPrompt(query, items, SEARCH_READ_PAGES), fast = true,
                    maxTokens = DeepResearchEngine.FAST_MAX_TOKENS,
                )
                val picks = parseScreenPicks(raw, results.size, SEARCH_READ_PAGES)
                val read = (picks + results.indices).distinct().take(SEARCH_READ_PAGES).map { results[it] }
                if (read.any(::holds)) screenHits++
            }
        }
        val line = "search screen spike: $answerable searches with the gold answer somewhere in their results; " +
            "read pages hold it: engine order $engineHits, screened $screenHits"
        println(line)
        Files.writeString(Paths.get(prop("dir") ?: DEFAULT_BENCH_DIR).resolve("search-screen-spike.txt"), line + "\n")
        assertTrue("no recorded searches found under $dir", answerable > 0)
    }

    @Test
    fun researchScreen() = runBlocking {
        val settings = benchSettings()
        val providers = providers()
        val engine = DeepResearchEngine(complete = { _, _, _, _ -> null }, search = { _, _, _ -> emptyList() }, read = { it })
        val reads = DeepResearchEngine.DEFAULT_MAX_SOURCES
        var answerable = 0
        var rankedHits = 0
        var screenHits = 0
        for ((id, qa) in gold()) {
            val (question, answer) = qa
            val folder = corpus.resolve(id)
            if (!Files.exists(folder.resolve("searches.json"))) continue
            val pages = pagesOf(folder)
            val needle = normalized(answer)
            fun holds(source: ResearchSource) = normalized(pages[source.url]?.text ?: source.text.orEmpty()).contains(needle)
            val all = searchesOf(folder).values.flatten().distinctBy { it.url }
            val ranked = engine.rankSources(all)
            if (ranked.size <= reads || ranked.none(::holds)) continue
            answerable++
            if (engine.selectDiverseSources(ranked, reads).any(::holds)) rankedHits++
            val shown = ranked.take(DeepResearchEngine.SCREEN_CANDIDATES)
            val raw = completeViaProvider(
                providers, settings, screenPrompt(question, null, shown, reads), fast = true,
                maxTokens = DeepResearchEngine.FAST_MAX_TOKENS,
            )
            val picks = parseScreenPicks(raw, shown.size, reads).map { shown[it] }
            if (engine.selectDiverseSources((picks + ranked).distinctBy { it.url }, reads).any(::holds)) screenHits++
        }
        val line = "research screen spike: $answerable questions with the gold answer somewhere in their results; " +
            "the $reads pages read hold it: trust ranking $rankedHits, screened $screenHits"
        println(line)
        Files.writeString(Paths.get(prop("dir") ?: DEFAULT_BENCH_DIR).resolve("research-screen-spike.txt"), line + "\n")
        assertTrue("no recorded searches found under $corpus", answerable > 0)
    }
}

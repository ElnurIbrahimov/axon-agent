package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.search.SearchResult
import me.rerere.search.SearchResultCache
import me.rerere.search.SearchService
import me.rerere.search.SearchServiceOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class SearchToolsTest {
    @Test
    fun `exa search tool exposes optional evidence parameters`() {
        val settings = Settings(
            searchServices = listOf(SearchServiceOptions.ExaOptions()),
            searchServiceSelected = 0,
        )
        val searchTool = createSearchTools(settings).single { it.name == "search_web" }
        val schema = searchTool.parameters() as InputSchema.Obj

        assertEquals(listOf("query"), schema.required)
        assertTrue(schema.properties.containsKey("startPublishedDate"))
        assertTrue(schema.properties.containsKey("endPublishedDate"))
        assertTrue(schema.properties.containsKey("includeDomains"))
        assertTrue(schema.properties.containsKey("excludeDomains"))
        assertTrue(schema.properties.containsKey("maxAgeHours"))
    }

    @Test
    fun `exa scrape tool keeps url required and freshness optional`() {
        val settings = Settings(
            searchServices = listOf(SearchServiceOptions.ExaOptions()),
            searchServiceSelected = 0,
        )
        val scrapeTool = createSearchTools(settings).single { it.name == "scrape_web" }
        val schema = scrapeTool.parameters() as InputSchema.Obj

        assertEquals(listOf("url"), schema.required)
        assertTrue(schema.properties.containsKey("maxAgeHours"))
    }

    @Test
    fun `search tool serves a cached result without hitting the network`() = runBlocking {
        // Free-search round (Phase A): a seeded cache entry for the exact key the tool
        // computes must short-circuit the engine entirely - no socket is opened.
        val fixedId = Uuid.parse("00000000-0000-0000-0000-0000000000aa")
        val options = SearchServiceOptions.DuckDuckGoOptions(id = fixedId)
        val settings = Settings(
            searchServices = listOf(options),
            searchServiceSelected = 0,
        )
        val searchTool = createSearchTools(settings).single { it.name == "search_web" }
        val args = buildJsonObject { put("query", "cached query") }
        val cache = SearchService.resultCache
        val cacheKey = SearchResultCache.cacheKeyFor(
            serviceId = fixedId,
            resultSize = settings.searchCommonOptions.resultSize,
            params = args,
            optionsFingerprint = options.hashCode(),
        )
        cache.put(
            cacheKey,
            SearchResult(
                items = listOf(
                    SearchResult.SearchResultItem(
                        title = "Cached Title",
                        url = "https://e.com/cached",
                        text = "cached snippet",
                    )
                ),
                retrievedAt = "2026-09-30T00:00:00Z",
            ),
        )
        try {
            val parts = searchTool.execute(args)
            val text = (parts.single() as UIMessagePart.Text).text
            assertTrue("served the cached title", text.contains("Cached Title"))
            assertTrue("reports the fetch-time retrievedAt", text.contains("2026-09-30T00:00:00Z"))
        } finally {
            cache.clear()
        }
    }

    @Test
    fun `with a page reader the results carry the page's best passages`() = runBlocking {
        // Research upgrade R3.1 - the Search depth answers from page text, not captions.
        val fixedId = Uuid.parse("00000000-0000-0000-0000-0000000000ab")
        val options = SearchServiceOptions.DuckDuckGoOptions(id = fixedId)
        val settings = Settings(searchServices = listOf(options), searchServiceSelected = 0)
        val args = buildJsonObject { put("query", "kakapo population") }
        val cache = SearchService.resultCache
        cache.put(
            SearchResultCache.cacheKeyFor(
                serviceId = fixedId,
                resultSize = settings.searchCommonOptions.resultSize,
                params = args,
                optionsFingerprint = options.hashCode(),
            ),
            SearchResult(
                items = listOf(SearchResult.SearchResultItem(title = "Kakapo", url = "https://e.com/kakapo", text = "caption")),
                retrievedAt = "2026-11-02T00:00:00Z",
            ),
        )
        val read = mutableListOf<String>()
        val searchTool = createSearchTools(settings, pageReader = { url ->
            read += url
            "Intro about parrots.\n\nThe kakapo population reached 252 birds in 2022."
        }).single { it.name == "search_web" }
        try {
            val text = (searchTool.execute(args).single() as UIMessagePart.Text).text
            assertEquals(listOf("https://e.com/kakapo"), read)
            assertTrue("passages field present", text.contains("\"passages\""))
            assertTrue("answer passage carried", text.contains("252 birds"))
        } finally {
            cache.clear()
        }
    }

    @Test
    fun `search tool exposes a per-call max_results cap without losing engine params`() {
        val settings = Settings(
            searchServices = listOf(SearchServiceOptions.DuckDuckGoOptions()),
            searchServiceSelected = 0,
        )
        val searchTool = createSearchTools(settings).single { it.name == "search_web" }
        val schema = searchTool.parameters() as InputSchema.Obj

        assertTrue(schema.properties.containsKey("max_results"))
        assertTrue("engine params survive", schema.properties.containsKey("recency"))
        assertTrue("query stays required", schema.required?.contains("query") == true)
    }

    @Test
    fun `per-call max_results overrides the app result size end to end`() = runBlocking {
        // Seed the cache under the OVERRIDDEN size; a chain that ignored max_results would
        // compute a different key (the app default is 10), miss, and try the network.
        val fixedId = Uuid.parse("00000000-0000-0000-0000-0000000000dd")
        val options = SearchServiceOptions.DuckDuckGoOptions(id = fixedId)
        val settings = Settings(
            searchServices = listOf(options),
            searchServiceSelected = 0,
        )
        val searchTool = createSearchTools(settings).single { it.name == "search_web" }
        val args = buildJsonObject {
            put("query", "sized query")
            put("max_results", 3)
        }
        val cache = SearchService.resultCache
        val key = SearchResultCache.cacheKeyFor(serviceId = fixedId, resultSize = 3, params = args, optionsFingerprint = options.hashCode())
        cache.put(
            key,
            SearchResult(
                items = listOf(
                    SearchResult.SearchResultItem(
                        title = "Small Set",
                        url = "https://e.com/small",
                        text = "sized snippet",
                    )
                ),
                retrievedAt = "2026-10-02T00:00:00Z",
            ),
        )
        try {
            val text = (searchTool.execute(args).single() as UIMessagePart.Text).text
            assertTrue("served the max_results-sized cached entry", text.contains("Small Set"))
        } finally {
            cache.clear()
        }
    }

    @Test
    fun `a long result's text is cut to 2000 characters plus an ellipsis`() {
        val long = SearchResult.SearchResultItem(title = "Long", url = "https://e.com/long", text = "a".repeat(9_000))
        val short = SearchResult.SearchResultItem(title = "Short", url = "https://e.com/short", text = "b".repeat(2_000))

        val cut = capResultText(long, 2_000, 24 * 1024)
        assertEquals("a".repeat(2_000) + "…", cut.text)
        assertEquals("other fields are kept", "https://e.com/long", cut.url)
        assertEquals("text at the cap is left alone", short, capResultText(short, 2_000, 24 * 1024))
    }

    @Test
    fun `a cyrillic result is cut by its bytes, not its characters`() {
        val item = SearchResult.SearchResultItem(title = "Ж", url = "https://e.ru/zh", text = "ж".repeat(3_000))

        assertEquals("ж".repeat(1_229) + "…", capResultText(item, 2_000, 2_458).text)
    }

    @Test
    fun `an emoji at the cut point is not split`() {
        val item = SearchResult.SearchResultItem(title = "E", url = "https://e.com/e", text = "a".repeat(1_999) + "😀" + "b".repeat(100))

        assertEquals("a".repeat(1_999) + "…", capResultText(item, 2_000, 24 * 1024).text)
        val byteCut = item.copy(text = "a".repeat(10) + "😀" + "b".repeat(10))
        assertEquals("cut by bytes inside the emoji", "a".repeat(10) + "…", capResultText(byteCut, 2_000, 12).text)
    }

    @Test
    fun `ten long cyrillic results fit the tool output with every citation id`() = runBlocking {
        val fixedId = Uuid.parse("00000000-0000-0000-0000-0000000000ef")
        val options = SearchServiceOptions.DuckDuckGoOptions(id = fixedId)
        val settings = Settings(searchServices = listOf(options), searchServiceSelected = 0)
        val args = buildJsonObject { put("query", "цена батареи") }
        val cache = SearchService.resultCache
        cache.put(
            SearchResultCache.cacheKeyFor(
                serviceId = fixedId,
                resultSize = settings.searchCommonOptions.resultSize,
                params = args,
                optionsFingerprint = options.hashCode(),
            ),
            SearchResult(
                items = (1..10).map { n ->
                    SearchResult.SearchResultItem(
                        title = "Цена батареи, обзор $n",
                        url = "https://news.example.ru/articles/battery-price-$n",
                        text = "Цена батареи снизилась. ".repeat(400).take(8_000),
                    )
                },
            ),
        )
        try {
            val text = (createSearchTools(settings).single { it.name == "search_web" }.execute(args).single() as UIMessagePart.Text).text
            val bytes = text.toByteArray(Charsets.UTF_8).size
            assertTrue("output is $bytes bytes", bytes <= me.rerere.rikkahub.data.ai.MAX_TOOL_OUTPUT_BYTES)
            val items = kotlinx.serialization.json.Json.parseToJsonElement(text).jsonObject["items"]!!.jsonArray
            assertEquals(10, items.size)
            assertEquals(10, items.map { it.jsonObject["id"]!!.jsonPrimitive.content }.toSet().size)
        } finally {
            cache.clear()
        }
    }

    @Test
    fun `ten long cyrillic results and four page reads fit the tool output with every citation id`() = runBlocking {
        val fixedId = Uuid.parse("00000000-0000-0000-0000-0000000000f0")
        val options = SearchServiceOptions.DuckDuckGoOptions(id = fixedId)
        val settings = Settings(searchServices = listOf(options), searchServiceSelected = 0)
        val args = buildJsonObject { put("query", "цена батареи") }
        val cache = SearchService.resultCache
        cache.put(
            SearchResultCache.cacheKeyFor(
                serviceId = fixedId,
                resultSize = settings.searchCommonOptions.resultSize,
                params = args,
                optionsFingerprint = options.hashCode(),
            ),
            SearchResult(
                items = (1..10).map { n ->
                    SearchResult.SearchResultItem(
                        title = "Цена батареи, обзор $n",
                        url = "https://news.example.ru/articles/battery-price-$n",
                        text = "Цена батареи снизилась. ".repeat(400).take(8_000),
                    )
                },
            ),
        )
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val page = "Цена батареи за киловатт-час снова упала в этом году. ".repeat(400).take(20_000)
        try {
            val tool = createSearchTools(settings, pageReader = { reads.incrementAndGet(); page }).single { it.name == "search_web" }
            val text = (tool.execute(args).single() as UIMessagePart.Text).text
            val bytes = text.toByteArray(Charsets.UTF_8).size
            val items = kotlinx.serialization.json.Json.parseToJsonElement(text).jsonObject["items"]!!.jsonArray
            assertEquals("four pages read", 4, reads.get())
            assertEquals("four results carry passages", 4, items.count { it.jsonObject.containsKey("passages") })
            assertTrue("output is $bytes bytes", bytes <= me.rerere.rikkahub.data.ai.MAX_TOOL_OUTPUT_BYTES)
            assertEquals(10, items.size)
            assertEquals(10, items.map { it.jsonObject["id"]!!.jsonPrimitive.content }.toSet().size)
            items.flatMap { it.jsonObject["passages"]?.jsonArray.orEmpty() }.forEach { passage ->
                val size = passage.jsonPrimitive.content.toByteArray(Charsets.UTF_8).size
                assertTrue("a passage is $size bytes", size <= 1_024)
            }
        } finally {
            cache.clear()
        }
    }

    @Test
    fun `ten exa results with long highlights and a long answer fit the tool output, dropping whole results from the end`() = runBlocking {
        val fixedId = Uuid.parse("00000000-0000-0000-0000-0000000000f1")
        val options = SearchServiceOptions.ExaOptions(id = fixedId, apiKey = "test-key")
        val settings = Settings(searchServices = listOf(options), searchServiceSelected = 0)
        val args = buildJsonObject {
            put("query", "что изменилось на этой неделе")
            put("startPublishedDate", "2026-11-24")
        }
        val cache = SearchService.resultCache
        cache.put(
            SearchResultCache.cacheKeyFor(
                serviceId = fixedId,
                resultSize = settings.searchCommonOptions.resultSize,
                params = args,
                optionsFingerprint = options.hashCode(),
            ),
            SearchResult(
                answer = "На этой неделе цены на батареи снова снизились. ".repeat(100).take(3_000),
                items = (1..10).map { n ->
                    SearchResult.SearchResultItem(
                        title = "Цена батареи, обзор $n",
                        url = "https://news.example.ru/articles/battery-price-$n",
                        text = "Цена батареи снизилась. ".repeat(400).take(8_000),
                        publishedDate = "2026-11-2$n",
                        highlights = listOf("Цена батареи за киловатт-час упала. ".repeat(60).take(1_200)),
                    )
                },
            ),
        )
        try {
            val text = (createSearchTools(settings).single { it.name == "search_web" }.execute(args).single() as UIMessagePart.Text).text
            val bytes = text.toByteArray(Charsets.UTF_8).size
            assertTrue("output is $bytes bytes", bytes <= me.rerere.rikkahub.data.ai.MAX_TOOL_OUTPUT_BYTES)
            val json = kotlinx.serialization.json.Json.parseToJsonElement(text).jsonObject
            val items = json["items"]!!.jsonArray
            val omitted = json["omitted_results"]!!.jsonPrimitive.content.toInt()
            assertTrue("some results were dropped: $omitted", omitted > 0)
            assertEquals("every result is kept or counted", 10, items.size + omitted)
            assertEquals("the dropped ones are the last", (1..items.size).toList(), items.map { it.jsonObject["index"]!!.jsonPrimitive.content.toInt() })
            val ids = items.map { it.jsonObject["id"]!!.jsonPrimitive.content }
            assertTrue("every kept result has its citation id", ids.all { it.isNotBlank() })
            assertEquals(items.size, ids.toSet().size)
        } finally {
            cache.clear()
        }
    }

    @Test
    fun `search results reach the model with each text capped`() = runBlocking {
        val fixedId = Uuid.parse("00000000-0000-0000-0000-0000000000ee")
        val options = SearchServiceOptions.DuckDuckGoOptions(id = fixedId)
        val settings = Settings(searchServices = listOf(options), searchServiceSelected = 0)
        val args = buildJsonObject { put("query", "long pages") }
        val cache = SearchService.resultCache
        cache.put(
            SearchResultCache.cacheKeyFor(
                serviceId = fixedId,
                resultSize = settings.searchCommonOptions.resultSize,
                params = args,
                optionsFingerprint = options.hashCode(),
            ),
            SearchResult(
                items = listOf(SearchResult.SearchResultItem(title = "Long", url = "https://e.com/long", text = "z".repeat(9_000))),
            ),
        )
        try {
            val text = (createSearchTools(settings).single { it.name == "search_web" }.execute(args).single() as UIMessagePart.Text).text
            assertTrue("text cut at the cap", text.contains("z".repeat(2_000) + "…"))
            assertTrue("nothing past the cap", !text.contains("z".repeat(2_001)))
        } finally {
            cache.clear()
        }
    }

    @Test
    fun `fallback metadata marks the answering provider after a retryable failure`() = runBlocking {
        // Free-search round (Phase C): an unreachable primary (.invalid host fails DNS
        // instantly = retryable) must cascade to the secondary provider; the result JSON
        // then names the provider that answered and lists the failed attempt.
        // The SearXNG service resolves the .invalid host and fails with a DNS error
        // (IOException), which the chain classifies as retryable and cascades past.
        val secondaryId = Uuid.parse("00000000-0000-0000-0000-0000000000cc")
        val settings = Settings(
            searchServices = listOf(
                SearchServiceOptions.SearXNGOptions(
                    id = Uuid.parse("00000000-0000-0000-0000-0000000000bb"),
                    url = "http://no-such-host.invalid",
                ),
                SearchServiceOptions.DuckDuckGoOptions(id = secondaryId),
            ),
            searchServiceSelected = 0,
        )
        val searchTool = createSearchTools(settings).single { it.name == "search_web" }
        val args = buildJsonObject { put("query", "cascade query") }
        val cache = SearchService.resultCache
        val secondaryKey = SearchResultCache.cacheKeyFor(
            serviceId = secondaryId,
            resultSize = settings.searchCommonOptions.resultSize,
            params = args,
            optionsFingerprint = SearchServiceOptions.DuckDuckGoOptions(id = secondaryId).hashCode(),
        )
        cache.put(
            secondaryKey,
            SearchResult(
                items = listOf(
                    SearchResult.SearchResultItem(
                        title = "Cascade Hit",
                        url = "https://e.com/cascade",
                        text = "cascade snippet",
                    )
                ),
            ),
        )
        try {
            val text = (searchTool.execute(args).single() as UIMessagePart.Text).text
            assertTrue("answered via the secondary provider", text.contains("Built-in"))
            assertTrue("via field present", text.contains("via"))
            assertTrue("failed attempt recorded", text.contains("fallback_from"))
            assertTrue("failed provider named", text.contains("SearXNG"))
            assertTrue("secondary result served", text.contains("Cascade Hit"))
        } finally {
            cache.clear()
        }
    }
}

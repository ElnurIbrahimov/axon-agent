package me.rerere.search.vertical

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.search.SCRAPE_BODY_CAP
import me.rerere.search.SearchResult.SearchResultItem
import me.rerere.search.SearchService
import me.rerere.search.boundedBody
import me.rerere.search.net.withEgressGuard
import okhttp3.Request
import java.net.URLEncoder

/**
 * Research upgrade R2.3 - free, keyless specialist sources, chosen by the topic the research
 * planner gives each sub-question. General web engines rank pages by popularity; for papers,
 * medicine, code and tech discussion these indexes return the primary material directly
 * (abstracts, accepted answers, repositories). Probed from the owner's connection 2026-11-02.
 */
enum class VerticalKind(val wire: String) {
    PAPERS("papers"),
    HEALTH("health"),
    CODE("code"),
    TECH("tech"),

    /** Phase 5 - machine learning: papers, model cards. */
    ML("ml");

    companion object {
        fun of(value: String?): VerticalKind? = entries.firstOrNull { it.wire == value?.trim()?.lowercase() }
    }
}

object VerticalSearch {

    /** Results from every source for [kind], interleaved so each source's best result comes first. */
    suspend fun search(kind: VerticalKind, query: String, perSource: Int = 5): List<SearchResultItem> = coroutineScope {
        val sources: List<suspend (String, Int) -> List<SearchResultItem>> = when (kind) {
            VerticalKind.PAPERS -> listOf(::openAlex, ::arxiv, ::crossref)
            VerticalKind.HEALTH -> listOf(::europePmc, ::openAlex)
            VerticalKind.CODE -> listOf(::stackOverflow, ::github)
            VerticalKind.TECH -> listOf(::hackerNews)
            VerticalKind.ML -> listOf(::arxiv, ::huggingFacePapers, ::huggingFaceModels)
        }
        val lists = sources.map { source ->
            async { runCatching { source(query, perSource) }.getOrDefault(emptyList()) }
        }.awaitAll()
        interleave(lists)
    }

    internal suspend fun openAlex(query: String, limit: Int): List<SearchResultItem> =
        parseOpenAlex(get("api.openalex.org", "https://api.openalex.org/works?search=${enc(query)}&per-page=$limit"))

    internal suspend fun europePmc(query: String, limit: Int): List<SearchResultItem> =
        parseEuropePmc(
            get(
                "www.ebi.ac.uk",
                "https://www.ebi.ac.uk/europepmc/webservices/rest/search?query=${enc(query)}&format=json&resultType=core&pageSize=$limit",
            ),
        )

    internal suspend fun stackOverflow(query: String, limit: Int): List<SearchResultItem> =
        parseStackExchange(
            get(
                "api.stackexchange.com",
                "https://api.stackexchange.com/2.3/search/advanced?q=${enc(query)}&site=stackoverflow&order=desc&sort=relevance&pagesize=$limit",
            ),
        )

    internal suspend fun github(query: String, limit: Int): List<SearchResultItem> =
        parseGithubRepos(get("api.github.com", "https://api.github.com/search/repositories?q=${enc(query)}&per_page=$limit"))

    internal suspend fun hackerNews(query: String, limit: Int): List<SearchResultItem> =
        parseHackerNews(get("hn.algolia.com", "https://hn.algolia.com/api/v1/search?query=${enc(query)}&tags=story&hitsPerPage=$limit"))

    /** Phase 5 - arXiv's own index (Atom); every word must match, newest relevant first. */
    internal suspend fun arxiv(query: String, limit: Int): List<SearchResultItem> {
        val terms = arxivTerms(query) ?: return emptyList()
        // The Atom parser keeps every complete entry of a reply cut at the read limit.
        return parseArxiv(get("export.arxiv.org", "https://export.arxiv.org/api/query?search_query=${enc(terms)}&max_results=$limit", allowCut = true))
    }

    /** Phase 5 - Crossref: journal and conference records with citation counts. */
    internal suspend fun crossref(query: String, limit: Int): List<SearchResultItem> =
        parseCrossref(
            get(
                "api.crossref.org",
                "https://api.crossref.org/works?query=${enc(query)}&rows=$limit" +
                    "&select=DOI,title,URL,published,container-title,is-referenced-by-count,abstract",
            ),
        )

    /** Phase 5 - Hugging Face's paper index (arXiv papers the ML community follows). */
    internal suspend fun huggingFacePapers(query: String, limit: Int): List<SearchResultItem> =
        parseHuggingFacePapers(get("huggingface.co", "https://huggingface.co/api/papers/search?q=${enc(query)}")).take(limit)

    /** Phase 5 - Hugging Face models, most downloaded first. */
    internal suspend fun huggingFaceModels(query: String, limit: Int): List<SearchResultItem> =
        parseHuggingFaceModels(get("huggingface.co", "https://huggingface.co/api/models?search=${enc(query)}&limit=$limit&sort=downloads"))

    // ----- transport ----------------------------------------------------------------------

    /** Minimum spacing between calls to one host: these are shared, unauthenticated quotas. */
    private val spacingMs = mapOf(
        "api.github.com" to 6_000L,
        "api.stackexchange.com" to 1_000L,
        // arXiv asks for three seconds between calls.
        "export.arxiv.org" to 3_000L,
    )
    private val pacer = HostPacer(spacingMs = { host -> spacingMs[host] ?: 300L })

    /** [allowCut] keeps the first [SCRAPE_BODY_CAP] of a larger reply; a cut JSON reply would not parse. */
    private suspend fun get(host: String, url: String, allowCut: Boolean = false): String = withContext(Dispatchers.IO) {
        pacer.await(host)
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "AxonAgent-research/1.0")
            .header("Accept", "application/json")
            .build()
        SearchService.httpClient.withEgressGuard().newCall(request).execute().use { resp ->
            require(resp.isSuccessful) { "HTTP ${resp.code} from $host" }
            boundedBody(resp, SCRAPE_BODY_CAP, allowCut = allowCut)
        }
    }

    private fun enc(query: String) = URLEncoder.encode(query, "UTF-8")
}

// ----- parsing (pure; unit-tested) ---------------------------------------------------------

private val verticalJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; isLenient = true }

private fun parseRoot(body: String): JsonObject? =
    runCatching { verticalJson.parseToJsonElement(body).jsonObject }.getOrNull()

private fun JsonElement?.str(): String? =
    (this as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

internal fun parseOpenAlex(body: String): List<SearchResultItem> =
    parseRoot(body)?.arr("results").orEmpty().mapNotNull { element ->
        val work = element as? JsonObject ?: return@mapNotNull null
        val title = work["display_name"].str() ?: return@mapNotNull null
        // A readable open-access copy first, then the publisher landing page, then the DOI.
        val url = work.obj("open_access")?.get("oa_url").str()
            ?: work.obj("primary_location")?.get("landing_page_url").str()
            ?: work["doi"].str()
            ?: return@mapNotNull null
        val venue = work.obj("primary_location")?.obj("source")?.get("display_name").str()
        val abstract = work.obj("abstract_inverted_index")?.let(::rebuildAbstract).orEmpty()
        SearchResultItem(
            title = title,
            url = url,
            text = listOfNotNull(
                venue,
                work["cited_by_count"].str()?.let { "cited by $it" },
                abstract.takeIf { it.isNotBlank() },
            ).joinToString(" - ").take(700),
            publishedDate = work["publication_date"].str(),
        )
    }

/** OpenAlex ships abstracts as word -> positions; put the words back in order. */
internal fun rebuildAbstract(index: JsonObject): String {
    val words = sortedMapOf<Int, String>()
    index.forEach { (word, positions) ->
        (positions as? JsonArray)?.forEach { p -> p.jsonPrimitive.intOrNull?.let { words[it] = word } }
    }
    return words.values.joinToString(" ")
}

internal fun parseEuropePmc(body: String): List<SearchResultItem> =
    parseRoot(body)?.obj("resultList")?.arr("result").orEmpty().mapNotNull { element ->
        val paper = element as? JsonObject ?: return@mapNotNull null
        val title = paper["title"].str() ?: return@mapNotNull null
        val pmid = paper["pmid"].str()
        val doi = paper["doi"].str()
        val url = when {
            pmid != null -> "https://europepmc.org/article/MED/$pmid"
            doi != null -> "https://doi.org/$doi"
            else -> return@mapNotNull null
        }
        val journal = paper.obj("journalInfo")?.obj("journal")?.get("title").str()
        SearchResultItem(
            title = title,
            url = url,
            text = listOfNotNull(journal, paper["abstractText"].str()?.replace(Regex("<[^>]+>"), "")).joinToString(" - ").take(700),
            publishedDate = paper["firstPublicationDate"].str() ?: paper["pubYear"].str(),
        )
    }

internal fun parseStackExchange(body: String): List<SearchResultItem> =
    parseRoot(body)?.arr("items").orEmpty().mapNotNull { element ->
        val q = element as? JsonObject ?: return@mapNotNull null
        val title = q["title"].str()?.let(::unescapeHtml) ?: return@mapNotNull null
        val url = q["link"].str() ?: return@mapNotNull null
        val tags = q.arr("tags")?.mapNotNull { it.str() }.orEmpty()
        val answered = q["is_answered"].str() == "true"
        val score = q["score"].str()
        SearchResultItem(
            title = title,
            url = url,
            text = listOfNotNull(
                "Stack Overflow question" + (if (answered) ", answered" else ""),
                score?.let { "score $it" },
                tags.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = "tags: "),
            ).joinToString(" - "),
            publishedDate = q["creation_date"].str()?.toLongOrNull()?.let { java.time.Instant.ofEpochSecond(it).toString().take(10) },
        )
    }

internal fun parseGithubRepos(body: String): List<SearchResultItem> =
    parseRoot(body)?.arr("items").orEmpty().mapNotNull { element ->
        val repo = element as? JsonObject ?: return@mapNotNull null
        val name = repo["full_name"].str() ?: return@mapNotNull null
        val url = repo["html_url"].str() ?: return@mapNotNull null
        SearchResultItem(
            title = name,
            url = url,
            text = listOfNotNull(
                repo["description"].str(),
                repo["stargazers_count"].str()?.let { "$it stars" },
                repo["language"].str(),
            ).joinToString(" - "),
            publishedDate = repo["pushed_at"].str()?.take(10),
        )
    }

internal fun parseHackerNews(body: String): List<SearchResultItem> =
    parseRoot(body)?.arr("hits").orEmpty().mapNotNull { element ->
        val hit = element as? JsonObject ?: return@mapNotNull null
        val title = hit["title"].str() ?: return@mapNotNull null
        val id = hit["objectID"].str()
        // The story's own link when it has one; a text post is its discussion page.
        val url = hit["url"].str() ?: id?.let { "https://news.ycombinator.com/item?id=$it" } ?: return@mapNotNull null
        SearchResultItem(
            title = title,
            url = url,
            text = listOfNotNull(
                hit["points"].str()?.let { "$it points on Hacker News" },
                hit["num_comments"].str()?.let { "$it comments" },
                id?.let { "discussion: https://news.ycombinator.com/item?id=$it" },
            ).joinToString(" - "),
            publishedDate = hit["created_at"].str()?.take(10),
        )
    }

private val ARXIV_STOPWORDS = setOf(
    "the", "a", "an", "of", "and", "or", "in", "on", "for", "to", "with", "is", "are", "what", "how", "does", "do",
    "why", "which", "when", "work", "works", "best", "latest", "new", "vs", "versus", "between", "about", "using", "use",
)

/** arXiv's query language: up to six content words, all required (`all:w1 AND all:w2`). */
internal fun arxivTerms(query: String): String? =
    query.lowercase().split(Regex("[^\\p{L}\\p{N}-]+"))
        .filter { it.length >= 2 && it !in ARXIV_STOPWORDS }
        .distinct().take(6)
        .takeIf { it.isNotEmpty() }
        ?.joinToString(" AND ") { "all:$it" }

private fun xmlText(raw: String): String =
    unescapeHtml(raw.replace(Regex("<[^>]+>"), " ")).replace(Regex("\\s+"), " ").trim()

private fun xmlTag(block: String, tag: String): String? =
    Regex("<$tag(?:\\s[^>]*)?>(.*?)</$tag>", RegexOption.DOT_MATCHES_ALL).find(block)?.groupValues?.get(1)?.let(::xmlText)

private fun parseArray(body: String): JsonArray? =
    try {
        verticalJson.parseToJsonElement(body) as? JsonArray
    } catch (_: IllegalArgumentException) {
        null
    }

internal fun parseArxiv(body: String): List<SearchResultItem> =
    Regex("<entry>(.*?)</entry>", RegexOption.DOT_MATCHES_ALL).findAll(body).mapNotNull { match ->
        val entry = match.groupValues[1]
        val title = xmlTag(entry, "title")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val url = xmlTag(entry, "id")?.replace("http://", "https://") ?: return@mapNotNull null
        val authors = Regex("<name>(.*?)</name>").findAll(entry).map { xmlText(it.groupValues[1]) }.take(3).toList()
        SearchResultItem(
            title = title,
            url = url,
            text = listOfNotNull(
                "arXiv" + (if (authors.isNotEmpty()) " - " + authors.joinToString(", ") else ""),
                xmlTag(entry, "summary"),
            ).joinToString(" - ").take(700),
            publishedDate = xmlTag(entry, "published")?.take(10),
        )
    }.toList()

internal fun parseCrossref(body: String): List<SearchResultItem> =
    parseRoot(body)?.obj("message")?.arr("items").orEmpty().mapNotNull { element ->
        val work = element as? JsonObject ?: return@mapNotNull null
        val title = work.arr("title")?.firstOrNull().str() ?: return@mapNotNull null
        val url = work["URL"].str() ?: work["DOI"].str()?.let { "https://doi.org/$it" } ?: return@mapNotNull null
        val year = work.obj("published")?.arr("date-parts")?.firstOrNull()?.let { it as? JsonArray }
            ?.mapNotNull { it.str() }?.joinToString("-") { it.padStart(2, '0') }
        SearchResultItem(
            title = xmlText(title),
            url = url,
            text = listOfNotNull(
                work.arr("container-title")?.firstOrNull().str(),
                work["is-referenced-by-count"].str()?.let { "cited by $it" },
                work["abstract"].str()?.let(::xmlText),
            ).joinToString(" - ").take(700),
            publishedDate = year,
        )
    }

internal fun parseHuggingFacePapers(body: String): List<SearchResultItem> =
    parseArray(body).orEmpty().mapNotNull { element ->
        val paper = (element as? JsonObject)?.obj("paper") ?: return@mapNotNull null
        val id = paper["id"].str() ?: return@mapNotNull null
        val title = paper["title"].str() ?: return@mapNotNull null
        SearchResultItem(
            title = title,
            // The arXiv page reads better than the Hugging Face one.
            url = "https://arxiv.org/abs/$id",
            text = listOfNotNull(
                paper["upvotes"].str()?.let { "$it upvotes on Hugging Face Papers" },
                paper["ai_summary"].str() ?: paper["summary"].str(),
            ).joinToString(" - ").replace(Regex("\\s+"), " ").take(700),
            publishedDate = paper["publishedAt"].str()?.take(10),
        )
    }

internal fun parseHuggingFaceModels(body: String): List<SearchResultItem> =
    parseArray(body).orEmpty().mapNotNull { element ->
        val model = element as? JsonObject ?: return@mapNotNull null
        val id = model["id"].str() ?: model["modelId"].str() ?: return@mapNotNull null
        SearchResultItem(
            title = id,
            url = "https://huggingface.co/$id",
            text = listOfNotNull(
                "Hugging Face model",
                model["pipeline_tag"].str(),
                model["downloads"].str()?.let { "$it downloads" },
                model["likes"].str()?.let { "$it likes" },
                model["library_name"].str(),
            ).joinToString(" - "),
            publishedDate = model["createdAt"].str()?.take(10),
        )
    }

private fun unescapeHtml(text: String): String =
    text.replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")

/** Round-robin over several ranked lists, dropping repeated URLs. */
internal fun interleave(lists: List<List<SearchResultItem>>): List<SearchResultItem> {
    val out = LinkedHashMap<String, SearchResultItem>()
    val longest = lists.maxOfOrNull { it.size } ?: 0
    for (rank in 0 until longest) {
        lists.forEach { list -> list.getOrNull(rank)?.let { out.putIfAbsent(it.url, it) } }
    }
    return out.values.toList()
}

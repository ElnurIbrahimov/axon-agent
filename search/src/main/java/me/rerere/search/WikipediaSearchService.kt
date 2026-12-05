package me.rerere.search

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.search.SearchService.Companion.httpClient
import me.rerere.search.extract.ExtractMode
import me.rerere.search.extract.ScrapeSchema
import me.rerere.search.extract.WebExtractor
import me.rerere.search.net.hostIsBlockedLiteral
import me.rerere.search.net.withEgressGuard
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.jsoup.Jsoup

/**
 * Speed round - a third keyless index: the official MediaWiki API (no key, no scraping,
 * a genuinely independent surface). DDG and Bing both answer from scraped SERPs sharing
 * this device's IP reputation; when both hit anti-bot walls the free tier otherwise has
 * nothing left (SearXNG needs self-hosting). Wikipedia covers factual queries well;
 * results carry no publication dates.
 */
object WikipediaSearchService : SearchService<SearchServiceOptions.WikipediaOptions> {
    override val name: String = "Wikipedia"

    @Composable
    override fun Description() {
        Text(stringResource(R.string.wikipedia_desc_1))
    }

    override fun parameters(options: SearchServiceOptions.WikipediaOptions): InputSchema? =
        InputSchema.Obj(
            properties = buildJsonObject {
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "search keyword (best for facts, entities and background - not for news)")
                })
            },
            required = listOf("query")
        )

    override fun scrapingParameters(options: SearchServiceOptions.WikipediaOptions): InputSchema? =
        InputSchema.Obj(
            properties = buildJsonObject {
                put("url", buildJsonObject {
                    put("type", "string")
                    put("description", ScrapeSchema.URL_DESCRIPTION)
                })
                put("mode", buildJsonObject {
                    put("type", "string")
                    put("description", ScrapeSchema.MODE_DESCRIPTION)
                })
            },
            required = listOf("url"),
        )

    override suspend fun search(
        params: kotlinx.serialization.json.JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: SearchServiceOptions.WikipediaOptions
    ): Result<SearchResult> = withContext(Dispatchers.IO) {
        runCatching {
            val query = params["query"]?.jsonPrimitive?.content
                ?: error("query is required")
            val lang = sanitizeWikiLang(serviceOptions.language)
            val limit = commonOptions.resultSize.coerceIn(1, 50)

            val request = Request.Builder()
                .url(buildWikipediaSearchUrl(lang, query, limit))
                .header("User-Agent", ScrapeSchema.DEFAULT_USER_AGENT)
                .header("Accept", "application/json")
                .get()
                .build()

            val response = httpClient.withEgressGuard().newCall(request).await()
            if (!response.isSuccessful) {
                // Use the shared classifier (retryable: 401/402/403/
                // 404/408/409/423/425/429/5xx; fatal: 400/422) instead of the hand-rolled
                // 429/5xx split; it also closes the body like every other engine.
                searchResponseFailed(response, "response failed #${response.code} from Wikipedia")
            }
            val bodyRaw = boundedBody(response, WIKI_BODY_CAP)
            // A 200 that is not JSON (captcha / interstitial) is a temporary
            // upstream condition: classify it retryable so the chain falls through instead of
            // failing the whole search.
            try {
                parseWikipediaResponse(bodyRaw, lang, limit)
            } catch (_: kotlinx.serialization.SerializationException) {
                throw SearchRetryableException(
                    "Wikipedia returned a non-JSON 200 (challenge page?); retry or use another provider.",
                )
            } catch (_: IllegalArgumentException) {
                throw SearchRetryableException(
                    "Wikipedia returned a non-JSON 200 (challenge page?); retry or use another provider.",
                )
            }
        }
    }

    override suspend fun scrape(
        params: kotlinx.serialization.json.JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: SearchServiceOptions.WikipediaOptions
    ): Result<ScrapedResult> = withContext(Dispatchers.IO) {
        runCatching {
            val url = params["url"]?.jsonPrimitive?.contentOrNull?.trim() ?: ""
            require(url.isNotBlank()) { "url is required" }
            require(
                url.startsWith("http://", ignoreCase = true) ||
                    url.startsWith("https://", ignoreCase = true)
            ) {
                "url must be an absolute http(s) URL"
            }
            require(!hostIsBlockedLiteral(url.toHttpUrlOrNull()?.host)) {
                "blocked_private_address: $url"
            }
            val mode = when (params["mode"]?.jsonPrimitive?.contentOrNull?.lowercase()) {
                "text" -> ExtractMode.TEXT
                "links" -> ExtractMode.LINKS
                "metadata" -> ExtractMode.METADATA
                else -> ExtractMode.ARTICLE
            }

            val request = Request.Builder()
                .url(url)
                .header("User-Agent", ScrapeSchema.DEFAULT_USER_AGENT)
                .get()
                .build()

            httpClient.withEgressGuard().newCall(request).execute().use { resp ->
                require(resp.isSuccessful) { "HTTP ${resp.code} from $url" }
                val html = boundedBody(resp, SCRAPE_BODY_CAP, allowCut = true)
                val page = WebExtractor.extract(
                    html = html,
                    baseUrl = url,
                    mode = mode,
                    maxChars = 32 * 1024,
                    startIndex = 0,
                )
                require(page.text.isNotBlank() || mode != ExtractMode.ARTICLE) {
                    "no readable content extracted from $url"
                }
                ScrapedResult(
                    urls = listOf(
                        ScrapedResultUrl(
                            url = url,
                            content = page.text,
                            metadata = ScrapedResultMetadata(
                                title = page.title,
                                description = page.description,
                                language = page.language,
                            ),
                        ),
                    ),
                )
            }
        }
    }
}

/** Search envelopes are small; anything bigger than this is not a real answer. */
private const val WIKI_BODY_CAP = 512 * 1024

/** Wikipedia language editions are short ASCII codes, optionally with a dash suffix. */
internal val WIKI_LANG_PATTERN = Regex("^[a-z]{2,12}(-[a-z0-9]{1,8})?$")

/**
 * Sanitize the configured language into a hostname-safe edition code. Anything that is
 * not a plausible language code (dots, slashes, blanks) falls back to "en" - the value
 * lands in a URL host, so this is a correctness guard as much as a safety one.
 */
internal fun sanitizeWikiLang(raw: String): String {
    val candidate = raw.trim().lowercase()
    return if (WIKI_LANG_PATTERN.matches(candidate)) candidate else "en"
}

internal fun buildWikipediaSearchUrl(lang: String, query: String, limit: Int): String =
    "https://$lang.wikipedia.org/w/api.php".toHttpUrl().newBuilder()
        .addQueryParameter("action", "query")
        .addQueryParameter("list", "search")
        .addQueryParameter("srsearch", query)
        .addQueryParameter("srlimit", limit.toString())
        .addQueryParameter("format", "json")
        .build()
        .toString()

internal fun wikipediaPageUrl(lang: String, title: String): String =
    "https://$lang.wikipedia.org/wiki/".toHttpUrl().newBuilder()
        .addPathSegment(title.replace(' ', '_'))
        .build()
        .toString()

/**
 * Parse the MediaWiki `list=search` JSON: titles become article URLs, snippets arrive
 * with `<span class="searchmatch">` highlight markup that gets stripped to plain text.
 */
internal fun parseWikipediaResponse(bodyRaw: String, lang: String, limit: Int): SearchResult {
    val root = SearchService.json.parseToJsonElementOrRetryable(bodyRaw)
    val items = root.jsonObject["query"]?.jsonObject
        ?.get("search")?.jsonArray
        ?.mapNotNull { element ->
            val obj = element.jsonObject
            val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (title.isBlank()) return@mapNotNull null
            val snippetHtml = obj["snippet"]?.jsonPrimitive?.contentOrNull.orEmpty()
            SearchResult.SearchResultItem(
                title = title,
                url = wikipediaPageUrl(lang, title),
                text = Jsoup.parse(snippetHtml).text().trim(),
            )
        }
        ?.take(limit)
        .orEmpty()
    return SearchResult(items = items)
}

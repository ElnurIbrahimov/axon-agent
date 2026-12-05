package me.rerere.search

import android.util.Log
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.search.SearchResult.SearchResultItem
import me.rerere.search.SearchService.Companion.httpClient
import me.rerere.search.SearchService.Companion.json
import me.rerere.search.extract.ExtractMode
import me.rerere.search.extract.ScrapeSchema
import me.rerere.search.extract.WebExtractor
import me.rerere.search.net.hostIsBlockedLiteral
import me.rerere.search.net.withEgressGuard
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.net.URLEncoder

private const val TAG = "SearXNGService"

/**
 * Speed round - the SearXNG request URL. Optional fields are only appended when set, so an
 * untouched configuration keeps the legacy URL byte-identical. `time_range` maps to the
 * API's day/week/month/year filter; `safesearch` to 0 (off) / 1 (moderate) / 2 (strict).
 */
internal fun buildSearxngSearchUrl(
    baseUrl: String,
    query: String,
    engines: String,
    language: String,
    categories: String = "",
    timeRange: String = "",
    safesearch: String = "",
): String {
    val encodedQuery = URLEncoder.encode(query, "UTF-8")
    return "$baseUrl/search?q=$encodedQuery&format=json"
        .toHttpUrl()
        .newBuilder()
        .apply {
            if (engines.isNotBlank()) addQueryParameter("engines", engines)
            if (language.isNotBlank()) addQueryParameter("language", language)
            if (categories.isNotBlank()) addQueryParameter("categories", categories)
            if (timeRange.isNotBlank()) addQueryParameter("time_range", timeRange)
            if (safesearch.isNotBlank()) addQueryParameter("safesearch", safesearch)
        }
        .build()
        .toString()
}

object SearXNGService : SearchService<SearchServiceOptions.SearXNGOptions> {
    override val name: String = "SearXNG"

    @Composable
    override fun Description() {
        Text(stringResource(R.string.searxng_desc_1))
        Text(stringResource(R.string.searxng_desc_2))
    }

    override fun parameters(options: SearchServiceOptions.SearXNGOptions): InputSchema? =
        InputSchema.Obj(
            properties = buildJsonObject {
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "search keyword")
                })
                // search() honors a runtime recency filter but the
                // schema never declared it, so the model could not request one.
                put("recency", buildJsonObject {
                    put("type", "string")
                    put("description", "optional recency filter (day/week/month/year); overrides the service time_range")
                })
            },
            required = listOf("query")
        )

    override fun scrapingParameters(options: SearchServiceOptions.SearXNGOptions): InputSchema? =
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
        params: JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: SearchServiceOptions.SearXNGOptions
    ): Result<SearchResult> = withContext(Dispatchers.IO) {
        runCatching {
            // An unconfigured URL is provider-side, not a client
            // error: a fatal require() here stopped the whole fallback chain.
            if (serviceOptions.url.isBlank()) {
                throw SearchRetryableException("SearXNG URL is not configured")
            }

            val query = params["query"]?.jsonPrimitive?.content ?: error("query is required")

            // The runtime recency filter now reaches SearXNG: the chain param
            // overrides the static per-service time_range option when present.
            val recency = params["recency"]?.jsonPrimitive?.contentOrNull?.lowercase()
            val effectiveTimeRange = when (recency) {
                "day" -> "day"
                "week" -> "week"
                "month" -> "month"
                "year" -> "year"
                else -> serviceOptions.timeRange
            }

            // 构建查询URL
            val baseUrl = serviceOptions.url.trimEnd('/')
            val url = buildSearxngSearchUrl(
                baseUrl = baseUrl,
                query = query,
                engines = serviceOptions.engines,
                language = serviceOptions.language,
                categories = serviceOptions.categories,
                timeRange = effectiveTimeRange,
                safesearch = serviceOptions.safesearch,
            )

            // 发送请求
            val request = Request.Builder()
                .url(url)
                .get()
                .apply {
                    // 添加HTTP Basic Auth支持
                    if (serviceOptions.username.isNotBlank() && serviceOptions.password.isNotBlank()) {
                        header("Authorization", Credentials.basic(serviceOptions.username, serviceOptions.password))
                    }
                }
                .build()

            // Route through the egress guard like every other
            // engine fetch. allowPrivate=true: the instance is user-configured and may be
            // self-hosted on the LAN; the guard still adds the resolver wrapper + 30s call
            // timeout without refusing a local SearXNG.
            val response = httpClient.withEgressGuard(allowPrivate = true).newCall(request).await()
            if (response.isSuccessful) {
                val bodyRaw = boundedBody(response, API_BODY_CAP)
                val searchResponse = decodeSearXNGResponse(bodyRaw)

                // An empty answer whose engines were all unresponsive is not
                // a genuine "no results": another provider may still answer.
                searxngUnresponsiveReason(searchResponse)?.let { reason ->
                    throw SearchRetryableException(reason)
                }

                // 转换为标准格式，取前 N 个结果
                val items = searchResponse.results
                    .take(commonOptions.resultSize)
                    .map { result ->
                        SearchResultItem(
                            title = result.title,
                            url = result.url,
                            text = result.content,
                            publishedDate = result.publishedDate
                        )
                    }

                return@withContext Result.success(SearchResult(items = items))
            } else {
                val errorBody = bodyPreview(boundedBody(response, ERROR_BODY_CAP, allowCut = true))
                Log.e(TAG, "SearXNG API error: ${response.code} - $errorBody")
                throw searxngFailureFor(response.code)
            }
        }
    }

    override suspend fun scrape(
        params: JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: SearchServiceOptions.SearXNGOptions
    ): Result<ScrapedResult> = withContext(Dispatchers.IO) {
        runCatching {
            val url = params["url"]?.jsonPrimitive?.contentOrNull?.trim()
            require(!url.isNullOrBlank()) { "url is required" }
            require(url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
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

            val guarded = httpClient.withEgressGuard()
            guarded.newCall(request).execute().use { resp ->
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


    @Serializable
    data class SearXNGResponse(
        @SerialName("results")
        val results: List<SearXNGResult>,
        /** [engine, reason] pairs SearXNG reports for engines it could not reach. */
        @SerialName("unresponsive_engines")
        val unresponsiveEngines: List<List<String>>? = null,
    )

    @Serializable
    data class SearXNGResult(
        @SerialName("url")
        val url: String,
        @SerialName("title")
        val title: String,
        @SerialName("content")
        val content: String,
        /** Instance-provided publication date when the engine exposed one. */
        @SerialName("publishedDate")
        val publishedDate: String? = null,
    )
}

/**
 * Classification for a SearXNG HTTP failure: provider-side refusals (rate limit, bot
 * filter, restart, auth on THIS instance) and 5xx cascade to another provider; client-side
 * 4xx (bad query/config) deliberately stop the fallback chain instead of shopping for a
 * provider that would reject the same input. The status set now lives in
 * the shared [isRetryableSearchStatus].
 */
internal fun searxngFailureFor(statusCode: Int): Exception =
    if (isRetryableSearchStatus(statusCode)) {
        SearchRetryableException(
            "SearXNG instance refused the request (HTTP $statusCode); another provider may answer."
        )
    } else {
        IllegalStateException("SearXNG request failed with status $statusCode")
    }

/**
 * A 2xx body that cannot be decoded (proxy interstitial, schema drift) is
 * retryable: it says nothing about the query, and another provider may answer it.
 */
internal fun decodeSearXNGResponse(bodyRaw: String): SearXNGService.SearXNGResponse =
    try {
        json.decodeOrRetryable<SearXNGService.SearXNGResponse>(bodyRaw)
    } catch (e: Exception) {
        Log.e(TAG, "Failed to decode SearXNG response: ${bodyPreview(bodyRaw)}", e)
        throw SearchRetryableException("Failed to decode SearXNG response: ${e.message}", e)
    }

/**
 * When SearXNG answers with zero results AND reports engines it could not
 * reach, the empty is not a genuine "no results" - another provider may still answer.
 * Returns the retryable reason, or null when the empty (or the answer) is genuine.
 */
internal fun searxngUnresponsiveReason(response: SearXNGService.SearXNGResponse): String? {
    if (response.results.isNotEmpty()) return null
    val engines = response.unresponsiveEngines.orEmpty()
        .mapNotNull { entry -> entry.firstOrNull() }
        .filter { it.isNotBlank() }
    if (engines.isEmpty()) return null
    return "all engines unresponsive: ${engines.joinToString(", ")}"
}

package me.rerere.search

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.search.SearchResult.SearchResultItem
import me.rerere.search.SearchService.Companion.httpClient
import me.rerere.search.extract.ExtractMode
import me.rerere.search.extract.ScrapeSchema
import me.rerere.search.extract.WebExtractor
import me.rerere.search.net.SearchCircuitBreaker
import me.rerere.search.net.hostIsBlockedLiteral
import me.rerere.search.net.withEgressGuard
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.util.Locale

/** Outcome of classifying a Bing SERP response. Pure + unit-testable (mirrors [DdgOutcome]). */
internal sealed interface BingOutcome {
    data class Results(val items: List<SearchResultItem>) : BingOutcome
    data object Empty : BingOutcome
    data class Blocked(val reason: String) : BingOutcome
}

/** HTTP statuses Bing is known to answer a block / rate-limit with. */
private val BING_BLOCKED_HTTP_STATUSES = setOf(403, 429, 503)

/**
 * Classify a Bing SERP into real results, a genuine empty, or a block.
 *
 * Grounded in live captures (2026-09-30):
 * - real results: one or more `li.b_algo` items;
 * - genuine empty: the `li.b_no` container ("There are no results for <query>");
 * - a 403/429/503/5xx status, or any unrecognised zero-result shape, is a Block - a
 *   retryable false-positive is safer than telling the model the web has nothing when
 *   the markup drifted or a challenge page was served.
 *
 * NOTE: the phrase "There are no results" also appears inside Bing's embedded JS bundles
 * on RESULT pages, so emptiness is detected by the DOM container (`li.b_no`), never by a
 * raw string search.
 */
internal fun classifyBingResponse(httpStatus: Int, html: String, limit: Int): BingOutcome {
    val results = parseBingResults(html, limit)
    if (results.isNotEmpty()) return BingOutcome.Results(results)

    if (httpStatus in BING_BLOCKED_HTTP_STATUSES || httpStatus >= 500) {
        return BingOutcome.Blocked("http $httpStatus")
    }

    val doc = Jsoup.parse(html)
    if (doc.select("li.b_no").isNotEmpty()) {
        return BingOutcome.Empty
    }
    return BingOutcome.Blocked("unrecognised empty response")
}

/** Parse the `li.b_algo` result containers; blank titles/links are skipped. */
internal fun parseBingResults(html: String, limit: Int): List<SearchResultItem> {
    val doc = Jsoup.parse(html)
    // Follow-up (L3-F4) - blanks must not consume the limit; DDG's parsers already
    // do mapNotNull(..).take(limit).
    return doc.select("li.b_algo").mapNotNull { element ->
        val title = element.select("h2").text()
        val href = element.select("h2 > a").attr("href")
        if (title.isBlank() || href.isBlank()) return@mapNotNull null
        val cite = element.select("cite").text().takeIf { it.isNotBlank() }
        SearchResultItem(
            title = title,
            url = resolveBingResultUrl(href, cite),
            text = element.select(".b_caption p").text(),
        )
    }.take(limit)
}

/**
 * Resolve a Bing result link to its real destination. Bing wraps results in
 * `bing.com/ck/a?...&u=a1<base64url>&...` click-trackers; the `u` parameter carries the
 * destination as base64url (optionally unpadded) after an "a1" prefix. Falls back to the
 * `<cite>` display URL, then to the raw href when neither resolves.
 */
internal fun resolveBingResultUrl(href: String, cite: String?): String {
    ckRedirectTarget(href)?.let { return it }
    if (!cite.isNullOrBlank() && cite.startsWith("http")) return cite
    return href
}

private fun ckRedirectTarget(href: String): String? {
    if (!href.contains("/ck/a")) return null
    val u = runCatching { href.toHttpUrlOrNull()?.queryParameter("u") }
        .getOrNull() ?: return null
    if (!u.startsWith("a1")) return null
    val payload = u.removePrefix("a1")
    val padded = payload + "=".repeat((4 - payload.length % 4) % 4)
    val bytes = runCatching { java.util.Base64.getUrlDecoder().decode(padded) }.getOrNull() ?: return null
    val target = String(bytes, Charsets.UTF_8)
    return target.takeIf { it.startsWith("http://") || it.startsWith("https://") }
}

/**
 * Build the Bing SERP URL. Recency maps onto Bing's age filters (ex1:"ez1|ez2|ez3" =
 * past day/week/month - verified live 2026-09-30: the result count collapses from
 * 125,000 (month) to 2,230 (day) as the window narrows). "year" is not honored by the
 * endpoint and is deliberately ignored rather than approximated.
 */
internal fun buildBingUrl(query: String, recency: String?): String {
    val base = "https://www.bing.com/search?q=" + URLEncoder.encode(query, "UTF-8")
    val ez = when (recency?.lowercase()) {
        "day" -> "ez1"
        "week" -> "ez2"
        "month" -> "ez3"
        else -> null
    }
    return if (ez != null) "$base&filters=ex1%3a%22$ez%22" else base
}

object BingSearchService : SearchService<SearchServiceOptions.BingLocalOptions> {
    override val name: String = "Bing"

    // Process-lifetime only: same convention as the DuckDuckGo breaker. The breaker lives
    // on the singleton so repeated blocks across calls stay visible without any persistence.
    private val breaker = SearchCircuitBreaker()

    @Composable
    override fun Description() {
        Text(stringResource(R.string.bing_desc))
    }

    override fun parameters(options: SearchServiceOptions.BingLocalOptions): InputSchema? =
        InputSchema.Obj(
            properties = buildJsonObject {
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "search keyword")
                })
                put("recency", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional recency filter: any (default), day, week, month. Use only when the question needs fresh results.")
                })
            },
            required = listOf("query")
        )

    override fun scrapingParameters(options: SearchServiceOptions.BingLocalOptions): InputSchema? =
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

    /** The browser-shaped Bing HTML request. */
    internal fun bingRequest(url: String, acceptLanguage: String): Request =
        Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
            .header(
                "Accept",
                "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8"
            )
            .header("Accept-Language", acceptLanguage)
            // No Accept-Encoding: OkHttp asks for gzip itself and only then unzips the reply.
            .header("Accept-Charset", "utf-8")
            .header("Connection", "keep-alive")
            .header("Referer", "https://www.bing.com/")
            .header("Cookie", "SRCHHPGUSR=ULSR=1")
            .build()

    override suspend fun search(
        params: JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: SearchServiceOptions.BingLocalOptions
    ): Result<SearchResult> = withContext(Dispatchers.IO) {
        val query = params["query"]?.jsonPrimitive?.content
            ?: return@withContext Result.failure(IllegalStateException("query is required"))

        if (!breaker.canAttempt()) {
            return@withContext Result.failure(bingRateLimited(breaker.remainingCooldownMillis()))
        }

        val url = buildBingUrl(query, params["recency"]?.jsonPrimitive?.contentOrNull)
        val locale = Locale.getDefault()
        val acceptLanguage = "${locale.language}-${locale.country},${locale.language}"

        runCatching {
            // Keyless SERP fetch through the shared OkHttp client
            // (settings proxy + egress guard). Jsoup.connect used the JVM's default
            // connection, so a configured proxy was bypassed entirely.
            val request = bingRequest(url, acceptLanguage)
            httpClient.withEgressGuard().newCall(request).execute().use { resp ->
                classifyBingResponse(resp.code, boundedBody(resp, SCRAPE_BODY_CAP, allowCut = true), commonOptions.resultSize)
            }
        }.fold(
            onSuccess = { outcome ->
                when (outcome) {
                    is BingOutcome.Results -> {
                        breaker.recordSuccess()
                        Result.success(SearchResult(items = outcome.items))
                    }

                    BingOutcome.Empty -> {
                        // A genuine empty SERP is a valid answer, not a failure: we reached
                        // Bing and it answered, so it does not invite a retry storm.
                        breaker.recordSuccess()
                        Result.success(SearchResult(items = emptyList()))
                    }

                    is BingOutcome.Blocked -> {
                        breaker.recordFailure()
                        Result.failure(bingBlocked(outcome.reason))
                    }
                }
            },
            onFailure = { e ->
                breaker.recordFailure()
                Result.failure(e)
            },
        )
    }

    override suspend fun scrape(
        params: JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: SearchServiceOptions.BingLocalOptions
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
}

/** Model-facing message for a Bing search short-circuited by the (already open) breaker. */
private fun bingRateLimited(remainingMs: Long): SearchRateLimitedException {
    val seconds = (remainingMs / 1000L).coerceAtLeast(1L)
    return SearchBreakerOpenException(
        "Bing search is cooling down after blocked or unrecognised responses. " +
            "Wait about ${seconds}s before searching again, and avoid firing many searches in quick succession."
    )
}

/** Model-facing message for a challenge/unrecognised page detected fresh (breaker not yet open). */
private fun bingBlocked(reason: String): SearchRateLimitedException =
    SearchRateLimitedException(
        "Bing returned an anti-bot challenge or an unrecognised page instead of results ($reason). " +
            "This usually clears in a few seconds; wait before retrying and avoid rapid repeated searches."
    )

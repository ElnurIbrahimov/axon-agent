package me.rerere.search

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.search.SearchResult.SearchResultItem
import me.rerere.search.SearchService.Companion.httpClient
import me.rerere.search.net.SearchCircuitBreaker
import me.rerere.search.net.withEgressGuard
import okhttp3.Request
import org.jsoup.Jsoup
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale

/** Outcome of classifying a Yahoo mobile results page. Pure + unit-testable (mirrors [BingOutcome]). */
internal sealed interface YahooOutcome {
    data class Results(val items: List<SearchResultItem>) : YahooOutcome
    data class Blocked(val reason: String) : YahooOutcome
}

private val YAHOO_BLOCKED_HTTP_STATUSES = setOf(403, 429, 503)

/**
 * Research upgrade R2.2 - Yahoo's mobile results page as a keyless engine. Its results come from
 * Bing's index, but it sits behind its own anti-bot layer, so it keeps answering when Bing's own
 * page soft-blocks (measured from the owner's connection on 2026-11-02: Bing returned no result
 * containers while Yahoo returned a full page). In agent tests across search engines Yahoo came
 * second only to Google (InfoDeepSeek, arXiv 2505.15872).
 *
 * Results are `section.algo-sr` blocks; the title is the link's aria-label, the destination is the
 * `/RU=` part of Yahoo's redirect link. Yahoo fills a page even for nonsense queries, so a page
 * with no result block is treated as a block (retryable), never as "the web has nothing".
 */
internal fun classifyYahooResponse(httpStatus: Int, html: String, limit: Int): YahooOutcome {
    val results = parseYahooResults(html, limit)
    if (results.isNotEmpty()) return YahooOutcome.Results(results)
    if (httpStatus in YAHOO_BLOCKED_HTTP_STATUSES || httpStatus >= 500) return YahooOutcome.Blocked("http $httpStatus")
    return YahooOutcome.Blocked("unrecognised empty response")
}

internal fun parseYahooResults(html: String, limit: Int): List<SearchResultItem> {
    val doc = Jsoup.parse(html)
    return doc.select("section.algo-sr, div.algo-sr").mapNotNull { block ->
        val link = block.selectFirst("a.s-title") ?: block.selectFirst("h3 a") ?: return@mapNotNull null
        val url = yahooTarget(link.attr("href")) ?: return@mapNotNull null
        val title = link.attr("aria-label").ifBlank {
            link.clone().also { it.select(".title-url").remove() }.text()
        }.trim()
        if (title.isBlank()) return@mapNotNull null
        SearchResultItem(
            title = title,
            url = url,
            text = block.selectFirst("div.compText")?.text().orEmpty(),
        )
    }.distinctBy { it.url }.take(limit)
}

private val YAHOO_RU = Regex("""/RU=([^/]+)/R[KS]=""")

/** The real destination inside a `r.search.yahoo.com/.../RU=<encoded>/RK=...` link; direct links pass through. */
internal fun yahooTarget(href: String): String? {
    val target = YAHOO_RU.find(href)?.groupValues?.get(1)
        ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
        ?: href.takeIf { !it.contains("search.yahoo.com") }
    return target?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
}

internal fun buildYahooUrl(query: String): String =
    "https://search.yahoo.com/mobile/s?p=" + URLEncoder.encode(query, "UTF-8")

object YahooSearchService : SearchService<SearchServiceOptions.YahooLocalOptions> {
    override val name: String = "Yahoo"

    private val breaker = SearchCircuitBreaker()

    @Composable
    override fun Description() {
        Text(stringResource(R.string.yahoo_desc))
    }

    override fun parameters(options: SearchServiceOptions.YahooLocalOptions): InputSchema? =
        InputSchema.Obj(
            properties = buildJsonObject {
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "search keyword")
                })
            },
            required = listOf("query"),
        )

    // Reading a page is engine-independent: the same guarded fetch + extraction as Bing's.
    override fun scrapingParameters(options: SearchServiceOptions.YahooLocalOptions): InputSchema? =
        BingSearchService.scrapingParameters(SearchServiceOptions.BingLocalOptions())

    override suspend fun search(
        params: JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: SearchServiceOptions.YahooLocalOptions,
    ): Result<SearchResult> = withContext(Dispatchers.IO) {
        val query = params["query"]?.jsonPrimitive?.content
            ?: return@withContext Result.failure(IllegalStateException("query is required"))
        if (!breaker.canAttempt()) {
            return@withContext Result.failure(yahooRateLimited(breaker.remainingCooldownMillis()))
        }
        val locale = Locale.getDefault()
        runCatching {
            val request = Request.Builder()
                .url(buildYahooUrl(query))
                .header("User-Agent", YAHOO_MOBILE_USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "${locale.language}-${locale.country},${locale.language};q=0.9,en;q=0.8")
                .build()
            httpClient.withEgressGuard().newCall(request).execute().use { resp ->
                classifyYahooResponse(resp.code, boundedBody(resp, SCRAPE_BODY_CAP, allowCut = true), commonOptions.resultSize)
            }
        }.fold(
            onSuccess = { outcome ->
                when (outcome) {
                    is YahooOutcome.Results -> {
                        breaker.recordSuccess()
                        Result.success(SearchResult(items = outcome.items))
                    }
                    is YahooOutcome.Blocked -> {
                        breaker.recordFailure()
                        Result.failure(yahooBlocked(outcome.reason))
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
        serviceOptions: SearchServiceOptions.YahooLocalOptions,
    ): Result<ScrapedResult> = BingSearchService.scrape(params, commonOptions, SearchServiceOptions.BingLocalOptions())
}

/** The mobile page is the lighter, steadier one; the desktop path answered 307/500 in testing. */
private const val YAHOO_MOBILE_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; SM-S928B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

/** Refused by Yahoo's own breaker without a call: the chain skips it without booking a failure. */
internal fun yahooRateLimited(remainingMs: Long): SearchRateLimitedException {
    val seconds = (remainingMs / 1000L).coerceAtLeast(1L)
    return SearchBreakerOpenException(
        "Yahoo search is cooling down after blocked or unrecognised responses. " +
            "Wait about ${seconds}s before searching again.",
    )
}

private fun yahooBlocked(reason: String): SearchRateLimitedException =
    SearchRateLimitedException(
        "Yahoo returned an anti-bot page or an unrecognised page instead of results ($reason). " +
            "Wait a few seconds before retrying.",
    )

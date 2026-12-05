package me.rerere.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Ten-lens 04-P3 - file-level pins for the search-provider hardening: Tinyfish honors the
 * caller's result cap; a non-JSON Wikipedia 200 is classified retryable; the Jsoup calls
 * document their timeout semantics.
 */
class SearchProviderHardeningPinsTest {

    private fun read(path: String) = File(path).readText().replace("\r\n", "\n")

    @Test
    fun `tinyfish honors the result cap`() {
        val src = read("src/main/java/me/rerere/search/TinyfishSearchService.kt")
        assertTrue(src.contains(".take(commonOptions.resultSize.coerceAtLeast(0))"))
    }

    @Test
    fun `tavily and perplexity send the clamped result count`() {
        // Both vendors take at most 20 (ResultCountClampTest); a raw result size up to 50 is a fatal 400.
        val tavily = read("src/main/java/me/rerere/search/TavilySearchService.kt")
        assertTrue(tavily.contains("put(\"max_results\", maxResults(commonOptions.resultSize))"))
        val perplexity = read("src/main/java/me/rerere/search/PerplexitySearchService.kt")
        assertTrue(perplexity.contains("put(\"max_results\", JsonPrimitive(maxResults(commonOptions.resultSize)))"))
    }

    @Test
    fun `wikipedia non-json 200 is retryable`() {
        val src = read("src/main/java/me/rerere/search/WikipediaSearchService.kt")
        assertTrue(src.contains("non-JSON 200"))
        assertTrue(src.contains("SearchRetryableException("))
    }

    @Test
    fun `await-based engines close their responses on every path`() {
        // deep-10 C16 - the failure helper now takes the Response (and closes it) and
        // boundedBody closes after reading; a raw `searchResponseFailed(response.code`
        // call would reintroduce the connection leak on failure paths.
        val offenders = File("src/main/java/me/rerere/search")
            .walkTopDown()
            .filter { it.extension == "kt" }
            .filter { it.readText().replace("\r\n", "\n").contains("searchResponseFailed(response.code") }
            .map { it.name }
            .toList()
        assertTrue("engines must pass the response: $offenders", offenders.isEmpty())
        val failures = read("src/main/java/me/rerere/search/SearchFailures.kt")
        assertTrue(failures.contains("response.close()"))
    }

    @Test
    fun `jsoup call sites document their timeout semantics`() {
        // Audit 2026-10-18 P1.4.2 - the keyless SERP fetch no longer opens its own
        // connection: it goes through the shared OkHttp client (proxy + egress guard), so
        // the old per-call Jsoup timeout notes moved to the client's own bounds.
        val ddg = read("src/main/java/me/rerere/search/DuckDuckGoSearchService.kt")
        val bing = read("src/main/java/me/rerere/search/BingSearchService.kt")
        assertTrue(!ddg.contains("Jsoup.connect(url"))
        assertTrue(!bing.contains("Jsoup.connect(url"))
        assertTrue(ddg.contains("httpClient.withEgressGuard()"))
        assertTrue(bing.contains("httpClient.withEgressGuard()"))
        assertTrue("SERP bodies stay bounded", ddg.contains("boundedBody(resp, SCRAPE_BODY_CAP, allowCut = true)"))
        assertTrue("SERP bodies stay bounded", bing.contains("boundedBody(resp, SCRAPE_BODY_CAP, allowCut = true)"))
    }

    @Test
    fun `an error body read never replaces the status failure`() {
        // An error body is log-only: refusing an oversized one would turn a fatal 400 into a
        // retryable "response larger than" failure.
        val offenders = File("src/main/java/me/rerere/search")
            .walkTopDown()
            .filter { it.extension == "kt" }
            .filter { file -> file.readText().contains("boundedBody(response, ERROR_BODY_CAP)") }
            .map { it.name }
            .toList()
        assertTrue("error bodies must allow a cut: $offenders", offenders.isEmpty())
    }

    @Test
    fun `no engine reads a response body unbounded`() {
        // Full-protocol follow-up (L3-F1) - every engine used body.string(), which buffers a
        // whole (possibly hostile/hung) response before any cap. All reads now go through
        // boundedBody; this pin keeps the module from sliding back.
        val offenders = File("src/main/java/me/rerere/search")
            .walkTopDown()
            .filter { it.extension == "kt" }
            .filter { file -> file.readText().replace("\r\n", "\n").contains("body.string()") }
            .map { it.name }
            .toList()
        assertTrue("engines still read the body unbounded: $offenders", offenders.isEmpty())
    }

    @Test
    fun `tinyfish surfaces all-urls-failed envelopes and bing skips blanks before the cap`() {
        val tiny = read("src/main/java/me/rerere/search/TinyfishSearchService.kt")
        assertTrue(tiny.contains("produced no content"))
        val bing = read("src/main/java/me/rerere/search/BingSearchService.kt")
        assertTrue(bing.contains(".mapNotNull { element ->"))
        assertTrue(Regex("}\\.take\\(limit\\)").containsMatchIn(bing))
    }

    @Test
    fun `doubao checks the status before it reads the reply`() {
        // It read the whole reply first: a failed read skipped parking the key, and the failure
        // message carried the whole reply.
        val doubao = read("src/main/java/me/rerere/search/DoubaoSearchService.kt")
        val statusCheck = doubao.indexOf("if (!response.isSuccessful) {")
        assertTrue(statusCheck in 0 until doubao.indexOf("boundedBody(response, API_BODY_CAP)"))
        assertTrue(
            doubao.contains(
                "\"Doubao search failed #\${response.code}: \${bodyPreview(boundedBody(response, ERROR_BODY_CAP, allowCut = true))}\")",
            ),
        )
    }

    @Test
    fun `arxiv keeps the complete entries of a reply over the read limit`() {
        // arXiv's parser takes every complete <entry> of a cut reply; the JSON sources still refuse one.
        val vertical = read("src/main/java/me/rerere/search/vertical/VerticalSearch.kt")
        assertTrue(vertical.contains("&max_results=\$limit\", allowCut = true)"))
        assertTrue(vertical.contains("boundedBody(resp, SCRAPE_BODY_CAP, allowCut = allowCut)"))
        assertEquals("only arXiv allows a cut", 1, vertical.split("allowCut = true").size - 1)
    }

    @Test
    fun `no engine puts a whole response body in a log or an error message`() {
        // A decode failure logged (in release builds too) and threw the whole body, up to 512 KB.
        val wholeBody = Regex("\\$\\{?bodyRaw\\b")
        val offenders = File("src/main/java/me/rerere/search")
            .walkTopDown()
            .filter { it.extension == "kt" }
            .filter { file -> wholeBody.containsMatchIn(file.readText()) }
            .map { it.name }
            .toList()
        assertTrue("engines still print the whole body: $offenders", offenders.isEmpty())
        for (engine in listOf("Exa", "Zhipu", "Bocha", "Metaso")) {
            val src = read("src/main/java/me/rerere/search/${engine}SearchService.kt")
            assertTrue("$engine logs a preview", src.contains("response: \${bodyPreview(bodyRaw)}\", it)"))
            assertTrue("$engine throws a preview", src.contains("Failed to decode response: \${bodyPreview(bodyRaw)}\")"))
        }
        val searxng = read("src/main/java/me/rerere/search/SearXNGService.kt")
        assertTrue(searxng.contains("Failed to decode SearXNG response: \${bodyPreview(bodyRaw)}\", e)"))
        // Error bodies (up to 4 KB) go into logs and failure messages as a preview too.
        val rawErrorBodies = File("src/main/java/me/rerere/search")
            .walkTopDown()
            .filter { it.extension == "kt" }
            .map { it.name to it.readText() }
            .filter { (_, src) ->
                src.split("boundedBody(response, ERROR_BODY_CAP").size != src.split("bodyPreview(boundedBody(response, ERROR_BODY_CAP").size
            }
            .map { it.first }
            .toList()
        assertTrue("error bodies without a preview: $rawErrorBodies", rawErrorBodies.isEmpty())
    }

    @Test
    fun `every engine that picks a key from several parks it when the reply fails`() {
        // A dead or exhausted key (401/402/403/429) kept being picked: only the AI providers parked it.
        // Tavily's spent-plan statuses (432/433) park through keyFailureStatus.
        val parkFirst = Regex(
            "(\\} else \\{|if \\(!response\\.isSuccessful\\) \\{)\\n\\s*" +
                "keyRoulette\\.markFailedForHttpStatus\\(serviceOptions\\.id\\.toString\\(\\), apiKey, " +
                "(response\\.code|keyFailureStatus\\(response\\.code\\))\\)",
        )
        val engines = File("src/main/java/me/rerere/search")
            .walkTopDown()
            .filter { it.extension == "kt" }
            .map { it.name to it.readText().replace("\r\n", "\n") }
            .filter { (_, src) -> src.contains("keyRoulette.next(") }
            .toList()
        assertEquals(
            listOf("DoubaoSearchService.kt", "ExaSearchService.kt", "LinkUpService.kt", "SerperSearchService.kt", "TavilySearchService.kt"),
            engines.map { it.first }.sorted(),
        )
        for ((name, src) in engines) {
            val picks = src.split("keyRoulette.next(").size - 1
            assertEquals("$name parks the key first in each failure branch", picks, parkFirst.findAll(src).count())
        }
        val tavily = engines.single { it.first == "TavilySearchService.kt" }.second
        assertEquals("Tavily parks a spent plan as a spent key", 2, tavily.split("apiKey, keyFailureStatus(response.code))").size - 1)
    }

    @Test
    fun `a spent tavily plan falls through to the next engine`() {
        // 432/433 were fatal (not a shared retryable status), so one spent key stopped the whole search.
        val tavily = read("src/main/java/me/rerere/search/TavilySearchService.kt")
        assertEquals(2, tavily.split("throw failureFor(response.code, ").size - 1)
        assertTrue("every failure goes through failureFor", !tavily.contains("searchResponseFailed("))
    }
}

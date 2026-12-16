package me.rerere.search

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.util.FailedKeyStore
import me.rerere.ai.util.KeyRoulette
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * What the search services send and how they read the answer, through the shared client they all
 * use (SearchService.httpClient, answered here without a network). These replace source pins that
 * read the services' files for the call text (B9c, P1t).
 */
class SearchServiceRequestTest {

    private val client = SearchService.httpClient
    private val roulette = SearchService.keyRoulette
    private val sent = mutableListOf<Request>()

    @Before
    fun setUp() {
        FailedKeyStore.resetForTest()
        SearchService.keyRoulette = KeyRoulette.default()
    }

    @After
    fun tearDown() {
        SearchService.httpClient = client
        SearchService.keyRoulette = roulette
        FailedKeyStore.resetForTest()
    }

    /** Every request is answered with [code] and [body]; the requests are kept in [sent]. */
    private fun answerWith(body: String, code: Int = 200, type: String = "application/json") {
        SearchService.httpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                sent += chain.request()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("")
                    .body(body.toResponseBody(type.toMediaType()))
                    .build()
            }
            .build()
    }

    private fun Request.bodyJson() = Json.parseToJsonElement(Buffer().also { body!!.writeTo(it) }.readUtf8()).jsonObject

    private val query = buildJsonObject { put("query", "battery prices") }

    @Test
    fun `tinyfish gives no more results than asked for`() {
        val results = (1..5).joinToString(",") { """{"title":"Result $it","url":"https://example.com/$it","snippet":"s$it"}""" }
        answerWith("""{"results":[$results]}""")
        val found = runBlocking {
            TinyfishSearchService.search(query, SearchCommonOptions(resultSize = 2), SearchServiceOptions.TinyfishOptions(apiKey = "key-t"))
        }.getOrThrow()
        assertEquals(listOf("Result 1", "Result 2"), found.items.map { it.title })
    }

    @Test
    fun `tavily and perplexity ask for at most the 20 results they take`() {
        answerWith("""{"query":"battery prices","results":[]}""")
        runBlocking {
            TavilySearchService.search(query, SearchCommonOptions(resultSize = 50), SearchServiceOptions.TavilyOptions(apiKey = "key-t"))
        }.getOrThrow()
        assertEquals(20, sent.single().bodyJson().getValue("max_results").jsonPrimitive.int)

        sent.clear()
        answerWith("""{"results":[]}""")
        runBlocking {
            PerplexitySearchService.search(query, SearchCommonOptions(resultSize = 50), SearchServiceOptions.PerplexityOptions(apiKey = "key-p"))
        }.getOrThrow()
        assertEquals(20, sent.single().bodyJson().getValue("max_results").jsonPrimitive.int)
    }

    @Test
    fun `a wikipedia 200 that is not json lets the search go on to the next engine`() {
        answerWith("<html><body>Please confirm you are human</body></html>", type = "text/html")
        val result = runBlocking {
            WikipediaSearchService.search(query, SearchCommonOptions(), SearchServiceOptions.WikipediaOptions())
        }
        assertTrue("retryable: ${result.exceptionOrNull()}", result.exceptionOrNull() is SearchRetryableException)
    }

    @Test
    fun `bing reads its result page through the shared client`() {
        // It used to open its own connection (Jsoup), past the settings proxy and the egress guard.
        answerWith(
            """<html><body><ol><li class="b_algo"><h2><a href="https://example.com/battery">Battery prices today</a></h2>""" +
                """<div class="b_caption"><p>Prices by brand.</p></div></li></ol></body></html>""",
            type = "text/html",
        )
        val found = runBlocking {
            BingSearchService.search(query, SearchCommonOptions(), SearchServiceOptions.BingLocalOptions())
        }.getOrThrow()
        assertEquals(1, sent.size)
        assertEquals(listOf("Battery prices today"), found.items.map { it.title })
    }
}

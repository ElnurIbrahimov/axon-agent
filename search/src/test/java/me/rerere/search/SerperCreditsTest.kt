package me.rerere.search

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.util.FailedKeyStore
import me.rerere.ai.util.KeyRoulette
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Serper answers a key with no credits left with 400 {"message":"Not enough credits"} (no public
 * docs; seen in other projects' logs). That key is parked like a spent key and the search falls back.
 */
class SerperCreditsTest {

    private val client = SearchService.httpClient
    private val roulette = SearchService.keyRoulette
    private val options = SearchServiceOptions.SerperOptions(id = Uuid.parse("00000000-0000-0000-0000-0000000000a1"), apiKey = "key-a")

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

    private fun searchAnswered(code: Int, body: String): Result<SearchResult> {
        SearchService.httpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_2)
                    .code(code)
                    .message("")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        return runBlocking {
            SerperSearchService.search(buildJsonObject { put("query", "battery price") }, SearchCommonOptions(), options)
        }
    }

    private fun parkedForMs(): Long =
        FailedKeyStore.parkedUntil(options.id.toString(), listOf("key-a")).getValue("key-a") - System.currentTimeMillis()

    @Test
    fun `a key with no credits is parked for the quota time and the search falls back`() {
        val result = searchAnswered(400, """{"message":"Not enough credits","statusCode":400}""")

        assertTrue("retryable: ${result.exceptionOrNull()}", result.exceptionOrNull() is SearchRetryableException)
        assertTrue("parked for ${parkedForMs()} ms", parkedForMs() in 29 * 60_000L..30 * 60_000L)
    }

    @Test
    fun `any other bad request still stops the search and leaves the key in rotation`() {
        val result = searchAnswered(400, """{"message":"Query is required","statusCode":400}""")

        val failure = result.exceptionOrNull()
        assertTrue("fatal: $failure", failure is IllegalStateException)
        assertTrue("the vendor's text reaches the message: ${failure?.message}", failure?.message.orEmpty().contains("Query is required"))
        assertEquals(0L, FailedKeyStore.parkedUntil(options.id.toString(), listOf("key-a")).getValue("key-a"))
    }
}

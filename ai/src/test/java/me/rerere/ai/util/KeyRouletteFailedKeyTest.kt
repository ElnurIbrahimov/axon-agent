package me.rerere.ai.util

import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.ui.UIMessage
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * deep-10 02-F1 - a key that failed auth/quota must be excluded from selection for its
 * TTL. With key affinity (one conversation -> one account, for provider-side prompt-cache
 * hits) the old behavior re-selected the dead key on every retry, so a conversation
 * could never recover. These tests pin: rotation off a failed key, TTL expiry, the
 * all-failed fallback, and the HTTP-status -> TTL classification.
 */
class KeyRouletteFailedKeyTest {

    private val roulette = KeyRoulette.default()

    @Before
    fun setUp() {
        FailedKeyStore.resetForTest()
    }

    @After
    fun tearDown() {
        FailedKeyStore.resetForTest()
    }

    private fun pinnedKey(keys: List<String>, affinity: String): String =
        keys[Math.floorMod(affinity.hashCode(), keys.size)]

    @Test
    fun `a pinned key that failed rotates to a working key`() {
        val keys = listOf("key-a", "key-b")
        val joined = keys.joinToString(",")
        val affinity = "conversation-1"
        val pinned = pinnedKey(keys, affinity)

        assertEquals("baseline: affinity pins the conversation", pinned, roulette.next(joined, "p1", affinity))

        roulette.markFailed("p1", pinned, 30 * 60 * 1000L)

        val next = roulette.next(joined, "p1", affinity)
        assertNotEquals("must rotate off the failed key", pinned, next)
        assertTrue(next in keys)
        assertEquals("the only selectable key wins", keys.first { it != pinned }, next)
    }

    @Test
    fun `failed keys are filtered without affinity too`() {
        val joined = "key-a,key-b"
        roulette.markFailed("p2", "key-a", 30 * 60 * 1000L)
        repeat(8) {
            assertEquals("key-b", roulette.next(joined, "p2", null))
        }
    }

    @Test
    fun `an expired failure entry stops filtering`() {
        val keys = listOf("key-a", "key-b")
        val joined = keys.joinToString(",")
        val affinity = "conversation-2"
        val pinned = pinnedKey(keys, affinity)

        roulette.markFailed("p3", pinned, 30 * 60 * 1000L)
        assertNotEquals(pinned, roulette.next(joined, "p3", affinity))

        // TTL already elapsed: the entry must not keep filtering the key.
        roulette.markFailed("p3", pinned, -1_000L)
        assertEquals(pinned, roulette.next(joined, "p3", affinity))
    }

    @Test
    fun `all keys failed falls back to trying them instead of throwing`() {
        val keys = listOf("key-a", "key-b")
        val joined = keys.joinToString(",")
        val affinity = "conversation-3"
        val pinned = pinnedKey(keys, affinity)

        roulette.markFailed("p4", "key-a", 30 * 60 * 1000L)
        roulette.markFailed("p4", "key-b", 30 * 60 * 1000L)

        assertEquals("all-failed fallback keeps the full list", pinned, roulette.next(joined, "p4", affinity))
    }

    @Test
    fun `a single configured key is still returned when failed`() {
        roulette.markFailed("p5", "solo", 30 * 60 * 1000L)
        assertEquals("solo", roulette.next("solo", "p5", "conversation-4"))
    }

    @Test
    fun `http status to TTL classification`() {
        assertEquals(30 * 60 * 1000L, failedKeyTtlMsFor(401))
        assertEquals(30 * 60 * 1000L, failedKeyTtlMsFor(402))
        // "Forbidden" often concerns one model or one message, not the key: short park.
        assertEquals(5 * 60 * 1000L, failedKeyTtlMsFor(403))
        assertEquals(5 * 60 * 1000L, failedKeyTtlMsFor(429))
        assertEquals(null, failedKeyTtlMsFor(400))
        assertEquals(null, failedKeyTtlMsFor(500))
        assertEquals(null, failedKeyTtlMsFor(200))
    }

    @Test
    fun `a 401 parks the key via the shared status helper`() {
        // Ten-lens 02-P2 - Claude/Google pools had no marking at all; the shared helper is
        // what their failure paths now call, so pin its behavior for a two-key pool.
        roulette.markFailedForHttpStatus("p6", "key-a", 401)
        repeat(4) {
            assertEquals("key-b", roulette.next("key-a,key-b", "p6", null))
        }
    }

    @Test
    fun `a 403 parks the key for about five minutes, not half an hour`() {
        val before = System.currentTimeMillis()
        roulette.markFailedForHttpStatus("p8", "key-a", 403)
        val parkedFor = FailedKeyStore.parkedUntil("p8", listOf("key-a", "key-b")).getValue("key-a") - before

        assertTrue("parked for $parkedFor ms", parkedFor in 4 * 60_000L..5 * 60_000L + 1_000L)
        assertEquals("the pool rotates off it meanwhile", "key-b", roulette.next("key-a,key-b", "p8", null))
    }

    @Test
    fun `a bad request or server error leaves the key in rotation`() {
        // Search engines call the helper on every failed reply; only key-level statuses park.
        roulette.markFailedForHttpStatus("p7", "key-a", 400)
        roulette.markFailedForHttpStatus("p7", "key-a", 503)
        assertEquals(mapOf("key-a" to 0L, "key-b" to 0L), FailedKeyStore.parkedUntil("p7", listOf("key-a", "key-b")))
        roulette.markFailedForHttpStatus("p7", "key-a", 429)
        assertTrue(FailedKeyStore.parkedUntil("p7", listOf("key-a", "key-b")).getValue("key-a") > 0L)
    }

    /** A host that rejects every request with a 401 and records the key header it was sent. */
    private class RejectingHost {
        val keysSeen: MutableList<String> = Collections.synchronizedList(mutableListOf())

        val client: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            (request.header("x-api-key") ?: request.header("x-goog-api-key"))?.let { keysSeen += it }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized")
                .body("""{"error":{"message":"bad key"}}""".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
    }

    private fun failureOf(block: suspend () -> Unit): Throwable? = runBlocking {
        try {
            withTimeout(5_000) { block() }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            e
        }
    }

    private fun parked(providerId: String, key: String): Boolean =
        FailedKeyStore.parkedUntil(providerId, listOf(key)).getValue(key) > 0L

    private val messages = listOf(UIMessage.user("Hello, Sam here"))

    @Test
    fun `claude reply and stream park the key a rejection names`() {
        val setting = ProviderSetting.Claude(apiKey = "key-claude", baseUrl = "https://claude.example/v1")
        val params = TextGenerationParams(model = Model(modelId = "claude-test"))
        val provider = ClaudeProvider(RejectingHost().client)

        assertTrue(failureOf { provider.generateText(setting, messages, params) } is HttpException)
        assertTrue("the reply parks the key", parked(setting.id.toString(), "key-claude"))

        FailedKeyStore.resetForTest()
        assertTrue(failureOf { provider.streamText(setting, messages, params).toList() } is HttpException)
        assertTrue("the stream parks the key", parked(setting.id.toString(), "key-claude"))
    }

    @Test
    fun `google reply and stream park the key a rejection names`() {
        val setting = ProviderSetting.Google(apiKey = "key-gemini", baseUrl = "https://gemini.example/v1beta")
        val params = TextGenerationParams(model = Model(modelId = "gemini-2.5-flash"))
        val provider = GoogleProvider(RejectingHost().client)

        assertTrue(failureOf { provider.generateText(setting, messages, params) } is HttpException)
        assertTrue("the reply parks the key", parked(setting.id.toString(), "key-gemini"))

        FailedKeyStore.resetForTest()
        assertTrue(failureOf { provider.streamText(setting, messages, params).toList() } is HttpException)
        assertTrue("the stream parks the key", parked(setting.id.toString(), "key-gemini"))
    }

    @Test
    fun `a claude stream keeps one conversation on its pinned key`() {
        // The key capture carries the conversation affinity key, so a multi-key pool keeps one
        // conversation on one account (provider-side prompt-cache hits).
        val keys = listOf("key-a", "key-b")
        val host = RejectingHost()
        val setting = ProviderSetting.Claude(apiKey = keys.joinToString(","), baseUrl = "https://claude.example/v1")
        val params = TextGenerationParams(model = Model(modelId = "claude-test"), sessionId = "conversation-leonie")

        failureOf { ClaudeProvider(host.client).streamText(setting, messages, params).toList() }

        assertEquals(pinnedKey(keys, "conversation-leonie"), host.keysSeen.single())
    }
}

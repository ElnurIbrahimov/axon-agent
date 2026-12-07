package me.rerere.ai.util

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

    @Test
    fun `claude and google failure paths park their keys`() {
        val claude = java.io.File("src/main/java/me/rerere/ai/provider/providers/claude/ClaudeProvider.kt").readText().replace("\r\n", "\n")
        // Full-protocol round - the capture now carries the conversation affinity key so a
        // multi-key pool keeps one conversation on one account (prompt-cache hits).
        assertTrue(
            claude.contains(
                "val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString(), params.sessionId)"
            )
        )
        // import + generateTextOnce + stream onFailure
        assertTrue(claude.split("markFailedForHttpStatus").size - 1 >= 3)

        val google = java.io.File("src/main/java/me/rerere/ai/provider/providers/google/GoogleProvider.kt").readText().replace("\r\n", "\n")
        assertTrue(google.contains("val (request, usedKey) = transformRequest("))
        // import + generateText + stream onFailure + generateImage
        assertTrue(google.split("markFailedForHttpStatus").size - 1 >= 4)
    }
}

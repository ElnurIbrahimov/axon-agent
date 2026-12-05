package me.rerere.search

import java.io.File
import me.rerere.search.net.SearchEngineGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.4.2/P1.4.5 - keyless engines must use the shared OkHttp client (proxy +
 * egress guard) instead of Jsoup.connect, and every attempt must funnel through the
 * per-engine in-flight cap + shared backoff.
 */
class SearchEngineGateTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `backoff grows exponentially and is capped`() {
        assertEquals(0L, SearchEngineGate.backoffMillisFor(0))
        assertEquals(2_000L, SearchEngineGate.backoffMillisFor(1))
        assertEquals(4_000L, SearchEngineGate.backoffMillisFor(2))
        assertEquals(8_000L, SearchEngineGate.backoffMillisFor(3))
        assertEquals(SearchEngineGate.MAX_BACKOFF_MS, SearchEngineGate.backoffMillisFor(20))
    }

    @Test
    fun `failure arms a shared cooldown and a success clears it`() {
        SearchEngineGate.reset()
        val engine = "test-engine"
        assertEquals(0L, SearchEngineGate.cooldownRemainingMs(engine, nowMs = 1_000L))
        val cooldown = SearchEngineGate.recordFailure(engine, nowMs = 1_000L)
        assertEquals(2_000L, cooldown)
        assertEquals(2_000L, SearchEngineGate.cooldownRemainingMs(engine, nowMs = 1_000L))
        assertEquals(500L, SearchEngineGate.cooldownRemainingMs(engine, nowMs = 2_500L))
        assertEquals(0L, SearchEngineGate.cooldownRemainingMs(engine, nowMs = 3_100L))
        // A second failure doubles the shared window.
        SearchEngineGate.recordFailure(engine, nowMs = 3_100L)
        assertEquals(4_000L, SearchEngineGate.cooldownRemainingMs(engine, nowMs = 3_100L))
        SearchEngineGate.recordSuccess(engine)
        assertEquals(0L, SearchEngineGate.cooldownRemainingMs(engine, nowMs = 3_100L))
        SearchEngineGate.reset()
    }

    @Test
    fun `keyless engines and the chain are wired through the shared client and gate`() {
        val bing = repoFile("search/src/main/java/me/rerere/search/BingSearchService.kt").readText().replace("\r\n", "\n")
        val ddg = repoFile("search/src/main/java/me/rerere/search/DuckDuckGoSearchService.kt").readText().replace("\r\n", "\n")
        assertTrue("Bing SERP no longer opens its own connection", !bing.contains("Jsoup.connect(url"))
        assertTrue("DDG SERP no longer opens its own connection", !ddg.contains("Jsoup.connect(url"))
        assertTrue("Bing fetch goes through the shared client", bing.contains("httpClient.withEgressGuard()"))
        assertTrue("DDG fetch goes through the shared client", ddg.contains("httpClient.withEgressGuard()"))
        assertTrue("the egress guard is applied to the shared client", bing.contains("withEgressGuard"))

        val chain = repoFile("search/src/main/java/me/rerere/search/SearchChain.kt").readText().replace("\r\n", "\n")
        assertTrue("every attempt runs under the gate", chain.contains("SearchEngineGate.run(engineId)"))
        assertTrue("retryable failures arm the shared cooldown", chain.contains("SearchEngineGate.recordFailure(engineId)"))
        assertTrue("success clears it", chain.contains("SearchEngineGate.recordSuccess(engineId)"))
        assertEquals(2, SearchEngineGate.MAX_IN_FLIGHT_PER_ENGINE)
    }
}

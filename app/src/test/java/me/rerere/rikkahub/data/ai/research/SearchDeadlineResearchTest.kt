package me.rerere.rikkahub.data.ai.research

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.4.1 - research's search budget scales with the provider count and the
 * same deadline is threaded into the chain, so a slow primary cannot truncate the cascade.
 */
class SearchDeadlineResearchTest {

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
    fun `the research search budget scales with the provider count and is capped`() {
        assertEquals(60_000L, scaledSearchTimeoutMs(1))
        assertEquals(120_000L, scaledSearchTimeoutMs(2))
        assertEquals(180_000L, scaledSearchTimeoutMs(3))
        assertEquals("capped", 180_000L, scaledSearchTimeoutMs(10))
        assertEquals("never zero/negative", 60_000L, scaledSearchTimeoutMs(0))
    }

    @Test
    fun `the deadline is threaded into the chain and truncation is disclosed`() {
        val engine = repoFile(
            "app/src/main/java/me/rerere/rikkahub/data/ai/research/DeepResearchEngine.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(engine.contains("internal fun scaledSearchTimeoutMs("))
        assertTrue("scaled budget used by the wrapper", engine.contains("searchWithinTimeout("))
        assertTrue(engine.contains("scaledSearchTimeoutMs(settings.searchServices.size)"))
        assertTrue("the deadline rides the chain", engine.contains("deadlineMs = deadline"))
        assertTrue(engine.contains("MAX_SEARCH_TIMEOUT_MS = 180_000L"))
        assertTrue(
            "coverage note discloses deadline truncation",
            engine.contains("were cut off by the search deadline"),
        )

        val chain = repoFile("search/src/main/java/me/rerere/search/SearchChain.kt").readText().replace("\r\n", "\n")
        assertTrue(chain.contains("deadlineMs: Long? = null"))
        assertTrue(chain.contains("search cascade truncated at the deadline"))
        assertTrue(chain.contains("not tried (search deadline reached)"))
        assertTrue("deadline truncation is carried to callers", chain.contains("val truncated: Boolean = false"))
    }
}

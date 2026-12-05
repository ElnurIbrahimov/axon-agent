package me.rerere.rikkahub.di

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 09-F2 - search traffic must carry a whole-call deadline without touching the
 * shared AI client's streaming timeouts. Source-pin because the module needs a full Koin
 * graph, an Android context and live settings to instantiate.
 */
class SearchHttpClientTimeoutTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found from ${System.getProperty("user.dir")}")
    }

    @Test
    fun `search client carries a 30s call timeout`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/di/DataSourceModule.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "the search init must derive a client with an explicit call timeout",
            src.contains(".callTimeout(SEARCH_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)"),
        )
        assertTrue(
            "the search call timeout must stay 30 seconds",
            src.contains("private const val SEARCH_CALL_TIMEOUT_SECONDS = 30L"),
        )
        assertTrue(
            "SearchService must still be initialized from the module",
            src.contains("SearchService.init("),
        )
    }

    @Test
    fun `shared AI client keeps its streaming timeouts`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/di/DataSourceModule.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "the shared client must keep the long streaming read timeout",
            src.contains(".readTimeout(10, TimeUnit.MINUTES)"),
        )
        assertTrue(
            "the shared client must keep the 20s connect timeout",
            src.contains(".connectTimeout(20, TimeUnit.SECONDS)"),
        )
    }
}

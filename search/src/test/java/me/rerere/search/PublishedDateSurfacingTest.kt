package me.rerere.search

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C24 (L13) - provider-supplied publication dates must survive into
 * SearchResultItem/ScrapedResultMetadata: Jina's publishedTime and Metaso's webpage.date
 * were modeled in neither direction (present in the API response, dropped on the floor),
 * while the research engine already ranks on `publishedDate`.
 */
class PublishedDateSurfacingTest {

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
    fun `jina and metaso surface provider dates`() {
        val jina = repoFile("search/src/main/java/me/rerere/search/JinaSearchService.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "search path",
            jina.contains("publishedDate = it.publishedTime?.takeIf(String::isNotBlank)"),
        )
        assertTrue(
            "scrape path",
            jina.contains("publishedDate = responseData.data.publishedTime?.takeIf(String::isNotBlank)"),
        )
        val metaso = repoFile("search/src/main/java/me/rerere/search/MetasoSearchService.kt").readText().replace("\r\n", "\n")
        assertTrue(metaso.contains("publishedDate = webpage.date.takeIf(String::isNotBlank)"))
    }
}

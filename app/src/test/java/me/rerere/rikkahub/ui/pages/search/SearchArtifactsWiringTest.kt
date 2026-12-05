package me.rerere.rikkahub.ui.pages.search

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the artifacts search arm: VM state + query, page section + viewer navigation. */
class SearchArtifactsWiringTest {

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
    fun `view model exposes the artifacts arm`() {
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/search/SearchVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("ARTIFACTS,"))
        assertTrue(vm.contains("var artifactResults by mutableStateOf"))
        assertTrue(vm.contains("artifactRepository.searchSummaries(query, 30)"))
        assertTrue(vm.contains("artifactResults = artifacts.await()"))
    }

    @Test
    fun `dao exposes the escaped LIKE search over summaries`() {
        val dao = repoFile("app/src/main/java/me/rerere/rikkahub/data/db/dao/ArtifactDAO.kt").readText().replace("\r\n", "\n")
        assertTrue(dao.contains("suspend fun searchSummaries(query: String, limit: Int): List<ArtifactSummary>"))
        assertTrue(dao.contains("LIKE '%' || :query || '%' ESCAPE '"))
    }

    @Test
    fun `page renders the artifacts section and opens the viewer`() {
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/search/SearchPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("SearchResultKind.ARTIFACTS -> R.string.search_kind_artifacts"))
        assertTrue(page.contains("item(key = \"section-artifacts\")"))
        assertTrue(page.contains("vm.artifactResults.isEmpty()"))
        assertTrue(page.contains("openArtifactViewer("))
    }
}

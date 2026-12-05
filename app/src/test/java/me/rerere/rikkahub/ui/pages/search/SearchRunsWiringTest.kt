package me.rerere.rikkahub.ui.pages.search

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the runs search arm: DAO query shape, repo escaping, VM state, page section. */
class SearchRunsWiringTest {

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
    fun `dao search declares ESCAPE on every arm and bounds with LIMIT`() {
        val dao = repoFile("app/src/main/java/me/rerere/rikkahub/data/agentrun/AgentRunDao.kt").readText().replace("\r\n", "\n")
        assertTrue(dao.contains("kind LIKE '%' || :q || '%' ESCAPE '\\\\'"))
        assertTrue(dao.contains("domain_id LIKE '%' || :q || '%' ESCAPE '\\\\'"))
        assertTrue(dao.contains("COALESCE(last_error,'') LIKE '%' || :q || '%' ESCAPE '\\\\'"))
        assertTrue(dao.contains("COALESCE(metadata_json,'') LIKE '%' || :q || '%' ESCAPE '\\\\'"))
        assertTrue(dao.contains("ORDER BY updated_at_ms DESC LIMIT :limit"))
    }

    @Test
    fun `repository escapes the user query before the DAO`() {
        val repo = repoFile("app/src/main/java/me/rerere/rikkahub/data/agentrun/AgentRunRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("dao.search(escapeLikeWildcards(query), limit)"))
    }

    @Test
    fun `view model and page expose the runs arm`() {
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/search/SearchVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("RUNS,"))
        assertTrue(vm.contains("var runResults by mutableStateOf"))
        assertTrue(vm.contains("agentRunRepository.search(query, 30)"))
        assertTrue(vm.contains("runResults = runs.await()"))

        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/search/SearchPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("SearchResultKind.RUNS -> R.string.search_kind_runs"))
        assertTrue(page.contains("item(key = \"section-runs\")"))
        assertTrue(page.contains("Screen.SettingAgentActivity"))
        assertTrue(page.contains("vm.runResults.isEmpty()"))
    }
}

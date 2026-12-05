package me.rerere.rikkahub.ui.pages.search

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the jobs search arm: VM state + query, page section + navigation. */
class SearchJobsWiringTest {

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
    fun `view model exposes the jobs arm`() {
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/search/SearchVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("JOBS,"))
        assertTrue(vm.contains("var jobResults by mutableStateOf"))
        assertTrue(vm.contains("scheduledJobRepository.search(query, 30)"))
        assertTrue(vm.contains("jobResults = jobs.await()"))
    }

    @Test
    fun `page renders the jobs section and navigates to the detail screen`() {
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/search/SearchPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("SearchResultKind.JOBS -> R.string.search_kind_jobs"))
        assertTrue(page.contains("item(key = \"section-jobs\")"))
        assertTrue(page.contains("Screen.ScheduledJobDetail(job.id)"))
        assertTrue(page.contains("vm.jobResults.isEmpty()"))
    }
}

package me.rerere.rikkahub.ui.pages.timeline

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** D-9 program Phase 9 - recap entry, sheet, VM registration and DAO counts are wired. */
class RecapWiringTest {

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

    private fun read(relative: String) = repoFile(relative).readText().replace("\r\n", "\n")

    @Test
    fun `timeline page hosts the recap entry and sheet`() {
        val page = read("app/src/main/java/me/rerere/rikkahub/ui/pages/timeline/TimelinePage.kt")
        assertTrue(page.contains("showRecap"))
        assertTrue(page.contains("HugeIcons.Analytics01"))
        assertTrue(page.contains("RecapSheet(vm = recapVm"))
        assertTrue(page.contains("val recapVm: RecapVM = koinViewModel()"))
        val module = read("app/src/main/java/me/rerere/rikkahub/di/ViewModelModule.kt")
        assertTrue(module.contains("viewModelOf(::RecapVM)"))
    }

    @Test
    fun `every recap source has a bounded count query`() {
        fun has(path: String, needle: String) = assertTrue(path, read(path).contains(needle))
        has("app/src/main/java/me/rerere/rikkahub/data/db/dao/ConversationDAO.kt", "countCreatedBetween")
        has("app/src/main/java/me/rerere/rikkahub/data/db/dao/MemoryDAO.kt", "countCreatedBetween")
        has("app/src/main/java/me/rerere/rikkahub/data/db/dao/ArtifactDAO.kt", "countCreatedBetween")
        has("app/src/main/java/me/rerere/rikkahub/data/db/dao/ResearchRunDao.kt", "countCreatedBetween")
        has("app/src/main/java/me/rerere/rikkahub/data/agentrun/AgentRunDao.kt", "countByStatusBetween")
        has("app/src/main/java/me/rerere/rikkahub/data/db/dao/CommitmentDao.kt", "countDoneBetween")
        has("app/src/main/java/me/rerere/rikkahub/data/db/dao/ScheduledJobRunDao.kt", "countStartedBetween")
    }

    @Test
    fun `recap strings exist in both locales`() {
        for (locale in listOf("values", "values-zh")) {
            val strings = read("app/src/main/res/$locale/strings.xml")
            for (key in listOf(
                "recap_entry", "recap_title", "recap_prev_month", "recap_next_month",
                "recap_chats", "recap_memories", "recap_artifacts",
                "recap_research", "recap_runs", "recap_runs_value", "recap_commitments",
                "recap_jobs", "recap_empty",
            )) {
                assertTrue("$locale $key", strings.contains("name=\"$key\""))
            }
        }
    }
}

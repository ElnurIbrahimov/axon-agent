package me.rerere.rikkahub.ui.pages.research

import java.io.File
import me.rerere.rikkahub.data.db.entity.ResearchRunEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the Research history feature: route, settings entry, screen wiring, pure helpers. */
class ResearchHistoryWiringTest {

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
    fun `research route is defined and registered`() {
        val activity = repoFile("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt").readText().replace("\r\n", "\n")
        assertTrue(activity.contains("data object SettingResearch : Screen"))
        assertTrue(activity.contains("entry<Screen.SettingResearch>"))
        // Phase H: the route opens the Activity page's Runs tab on its Research chip.
        assertTrue(activity.contains("TodayHubPage(initialTab = HubTab.Runs, runsKind = \"research\")"))
    }

    @Test
    fun `screen lists persisted runs, supports delete, share and copy`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/research/ResearchHistoryPage.kt").readText().replace("\r\n", "\n")
        assertTrue(src.contains("dao.observeRecent(100)"))
        assertTrue(src.contains("dao.deleteFinishedBefore(System.currentTimeMillis())"))
        // A delete stops the run and drops its notes and checkpoint before the row goes.
        assertTrue(src.contains("ResearchWork.delete(context, dao, checkpoints, runId)"))
        assertTrue(src.contains("fun shareResearchReport("))
        assertTrue(src.contains("fun copyResearchReport("))
    }

    @Test
    fun `strings exist in both locales`() {
        val en = repoFile("app/src/main/res/values/strings.xml").readText().replace("\r\n", "\n")
        val zh = repoFile("app/src/main/res/values-zh/strings.xml").readText().replace("\r\n", "\n")
        for (key in listOf(
            "research_history_empty",
            "research_history_clear",
            "research_history_sources",
        )) {
            assertTrue("en:$key", en.contains("name=\"$key\""))
            assertTrue("zh:$key", zh.contains("name=\"$key\""))
        }
    }

    @Test
    fun `agoLabel formats the list-level age`() {
        val now = 1_000_000_000_000L
        assertEquals("just now", agoLabel(now - 10_000, now))
        assertEquals("5m ago", agoLabel(now - 5 * 60_000, now))
        assertEquals("3h ago", agoLabel(now - 3 * 60 * 60_000, now))
        assertEquals("2d ago", agoLabel(now - 2 * 24 * 60 * 60_000, now))
    }

    @Test
    fun `researchSourcesOf tolerates missing and broken payloads`() {
        assertTrue(researchSourcesOf(ResearchRunEntity(id = "a", question = "q", status = "running", createdAt = 1, updatedAt = 1)).isEmpty())
        assertTrue(researchSourcesOf(ResearchRunEntity(id = "a", question = "q", status = "running", sourcesJson = "not-json", createdAt = 1, updatedAt = 1)).isEmpty())
    }

    // 2026-10-22 ten-lens L07-P2 - same false-empty flash as the commitment ledger.
    @Test
    fun `the history seeds null so the empty state is not shown before the first emission`() {
        val page = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/research/ResearchHistoryPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("initialValue = null"))
        assertTrue(page.contains("if (runs == null)"))
        assertTrue(page.contains("SkeletonList("))
    }
}

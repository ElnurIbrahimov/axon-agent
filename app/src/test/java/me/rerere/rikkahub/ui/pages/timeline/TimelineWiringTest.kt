package me.rerere.rikkahub.ui.pages.timeline

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wiring pins for the Life Timeline surface: route registered, drawer entry present,
 * ViewModel bound, and the strings exist in both locales.
 */
class TimelineWiringTest {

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
    fun `route, drawer and view model are wired`() {
        val route = repoFile("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt").readText().replace("\r\n", "\n")
        assertTrue(route.contains("data object Timeline : Screen"))
        assertTrue(route.contains("entry<Screen.Timeline>"))
        // Phase H: the route opens the Activity page on its Timeline tab.
        assertTrue(route.contains("TodayHubPage(initialTab = HubTab.Timeline)"))
        val module = repoFile("app/src/main/java/me/rerere/rikkahub/di/ViewModelModule.kt").readText().replace("\r\n", "\n")
        assertTrue(module.contains("viewModelOf(::TimelineVM)"))
    }

    @Test
    fun `semantic recall arm is wired`() {
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/timeline/TimelineVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("searchForTool(assistantId, text, SEMANTIC_LIMIT)"))
        assertTrue(vm.contains("query.debounce(SEMANTIC_DEBOUNCE_MS)"))
        assertTrue(vm.contains("val semanticHits = MutableStateFlow"))
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/timeline/TimelinePage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("(current.data + semanticHits)"))
    }

    @Test
    fun `timeline strings exist in both locales`() {
        val keys = listOf(
            "timeline_title", "timeline_today", "timeline_yesterday", "timeline_empty",
            "timeline_filter_all", "timeline_kind_chat", "timeline_kind_memory",
            "timeline_kind_artifact", "timeline_kind_research",
            "timeline_kind_run", "timeline_kind_job", "timeline_load_failed",
        )
        for (locale in listOf("values", "values-zh")) {
            val strings = repoFile("app/src/main/res/$locale/strings.xml").readText().replace("\r\n", "\n")
            for (key in keys) {
                assertTrue("$locale missing $key", strings.contains("name=\"$key\""))
            }
        }
    }
}

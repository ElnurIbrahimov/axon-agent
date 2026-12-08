package me.rerere.rikkahub.ui.pages.commitments

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wiring pins for the commitment ledger: route + drawer + ViewModel bound, the extractor
 * aux job wired into ChatService behind the memory gates, the DAO/store in DI, and the
 * strings present in both locales.
 */
class CommitmentsWiringTest {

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
        assertTrue(route.contains("data object Commitments : Screen"))
        assertTrue(route.contains("entry<Screen.Commitments>"))
        // The old route opens the Me page on its Commitments tab; MePageTest covers the tabs.
        assertTrue(route.contains("MePage(initialTab = MeTab.Commitments)"))
        // The sidebar entry is SidebarTest's behaviour test (Me).
        val module = repoFile("app/src/main/java/me/rerere/rikkahub/di/ViewModelModule.kt").readText().replace("\r\n", "\n")
        assertTrue(module.contains("viewModelOf(::CommitmentsVM)"))
    }

    @Test
    fun `extraction is wired with its own gate, decoupled from memory`() {
        val service = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        // improve-10 M01 - the merged extraction launches under EXTRACTION; the commitment
        // arm keeps its OWN gate inside the merged entry point (pinned below).
        assertTrue(service.contains("aux.extractAfterTurn(conversationId, assistant, headlessAtSchedule = extractionHeadless)"))
        // I8.2 - the extraction body moved to ChatAuxJobController.
        val aux = repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatAuxJobController.kt").readText().replace("\r\n", "\n")
        assertTrue(aux.contains("commitmentStore.addDrafts("))
        // Ten-lens 2026-10-11 5.8 - the commitment path must NOT consult the memory gates
        // (it used to ride the memory master toggle + memory-extraction setting).
        val fn = aux.substringAfter("fun extractCommitmentsAfterTurn").substringBefore("fun extractAfterTurn")
        assertTrue(fn.contains("settings.commitmentExtractionEnabled"))
        assertFalse(fn.contains("shouldExtractMemories"))
        // M01 - the merged entry must keep the commitment gate INDEPENDENT of the memory
        // gates: it computes wantCommitments from its own setting.
        val merged = aux.substringAfter("fun extractAfterTurn").take(4_000)
        assertTrue(merged.contains("settings.commitmentExtractionEnabled"))
        assertTrue(merged.contains("wantCommitments"))
        val dsm = repoFile("app/src/main/java/me/rerere/rikkahub/di/DataSourceModule.kt").readText().replace("\r\n", "\n")
        assertTrue(dsm.contains("get<AppDatabase>().commitmentDao()"))
        assertTrue(dsm.contains("me.rerere.rikkahub.data.commitments.CommitmentStore(get(), behaviorDao = "))
    }

    @Test
    fun `commitment strings exist in both locales`() {
        val keys = listOf(
            "commitments_title", "commitments_empty", "commitments_add_title",
            "commitments_add_hint", "commitments_due_none", "commitments_due_tomorrow",
            "commitments_due_next_week", "commitments_section_due", "commitments_section_open",
            "commitments_section_closed", "commitments_due_overdue", "commitments_due_today",
            "commitments_snooze_day", "commitments_drop", "commitments_reopen",
        )
        for (locale in listOf("values", "values-zh")) {
            val strings = repoFile("app/src/main/res/$locale/strings.xml").readText().replace("\r\n", "\n")
            for (key in keys) {
                assertTrue("$locale missing $key", strings.contains("name=\"$key\""))
            }
        }
    }

    // 2026-10-22 ten-lens L07-P2 - an emptyList() seed painted "No commitments yet" for the frames
    // before the first Room emission. Favorites/History/Entities already gate on null.
    @Test
    fun `the ledger seeds null and shows skeleton rows before the first emission`() {
        val vm = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/commitments/CommitmentsVM.kt").readText().replace("\r\n", "\n")
        assertTrue("state must be nullable", vm.contains("StateFlow<List<CommitmentEntity>?>"))
        assertTrue("seed must be null", vm.contains("WhileSubscribed(5_000), null)"))
        val page = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/commitments/CommitmentsPage.kt").readText().replace("\r\n", "\n")
        assertTrue("a loading branch must exist", page.contains("if (items == null)"))
        assertTrue(page.contains("SkeletonList("))
    }
}

package me.rerere.rikkahub.ui.pages.entities

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Backlog - People & things wiring: the entity browser is reachable, scoped like memory
 * writes, and localized. Guards against the "backend exists but no UI" class.
 */
class EntitiesWiringTest {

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
    fun `data layer exposes the entity list and per-entity memories`() {
        val dao = read("app/src/main/java/me/rerere/rikkahub/data/db/dao/MemoryDAO.kt")
        assertTrue(dao.contains("suspend fun entitiesOfAssistant(assistantId: String)"))
        val repo = read("app/src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt")
        assertTrue(repo.contains("suspend fun entitiesOfAssistant(assistantId: String): List<MemoryEntityRow>"))
        val vm = read("app/src/main/java/me/rerere/rikkahub/ui/pages/entities/EntitiesVM.kt")
        assertTrue(vm.contains("memoryRepository.entitiesOfAssistant(assistantId)"))
        assertTrue(vm.contains("memoryRepository.memoriesForEntity(entity.id)"))
        // scope mirrors memory writes: global-memory assistants use the shared scope
        assertTrue(vm.contains("MemoryRepository.GLOBAL_MEMORY_ID"))
    }

    @Test
    fun `the browser is reachable from the drawer and the nav graph`() {
        val screen = read("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt")
        assertTrue(screen.contains("data object Entities : Screen"))
        assertTrue(screen.contains("entry<Screen.Entities>"))
        // The old route opens the Me page on its People tab; MePageTest covers the tabs.
        assertTrue(screen.contains("MePage(initialTab = MeTab.People)"))
        // The sidebar entry is SidebarTest's behaviour test (Me).
        val module = read("app/src/main/java/me/rerere/rikkahub/di/ViewModelModule.kt")
        assertTrue(module.contains("viewModelOf(::EntitiesVM)"))
    }

    @Test
    fun `strings exist in both locales`() {
        for (locale in listOf("values", "values-zh")) {
            val strings = read("app/src/main/res/$locale/strings.xml")
            for (key in listOf("entities_title", "entities_empty", "entities_no_memories")) {
                assertTrue("$locale $key", strings.contains("name=\"$key\""))
            }
        }
    }
}

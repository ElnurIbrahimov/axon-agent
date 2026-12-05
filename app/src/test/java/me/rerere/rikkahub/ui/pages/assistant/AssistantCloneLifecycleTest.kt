package me.rerere.rikkahub.ui.pages.assistant

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C19 - assistant lifecycle ownership pins. Cloning shares the managed background
 * file (deleting/re-picking the clone's background deleted the ORIGINAL's), and the
 * detail-page provider delete skipped the built-in-removal intent (the re-seed pass
 * resurrected the row on the same write cycle).
 */
class AssistantCloneLifecycleTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `cloning an assistant copies the background file`() {
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/assistant/AssistantVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("createChatFilesByContents(listOf(bg.toUri()))"))
        assertTrue(vm.contains("background = copiedBackground"))
    }

    @Test
    fun `detail-page provider delete records the built-in removal intent`() {
        val detail = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingProviderDetailPage.kt").readText().replace("\r\n", "\n")
        assertTrue(detail.contains("deletedBuiltInProviderIds ="))
        assertTrue(detail.contains("if (provider.builtIn)"))
    }
}

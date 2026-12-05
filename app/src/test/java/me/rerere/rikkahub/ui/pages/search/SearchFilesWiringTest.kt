package me.rerere.rikkahub.ui.pages.search

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the files search arm: service bounds, VM state, page section + open/copy actions. */
class SearchFilesWiringTest {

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
    fun `file search skips hidden entries and stays bounded`() {
        val svc = repoFile("app/src/main/java/me/rerere/rikkahub/data/files/FileSearchService.kt").readText().replace("\r\n", "\n")
        assertTrue(svc.contains("name.startsWith('.')) continue"))
        assertTrue(svc.contains("visited >= visitCap"))
        assertTrue(svc.contains("globToRegex(trimmed)"))
    }

    @Test
    fun `view model and page expose the files arm`() {
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/search/SearchVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("FILES,"))
        assertTrue(vm.contains("var fileResults by mutableStateOf"))
        assertTrue(vm.contains("FileSearchService.search(query, FileSearchService.defaultRoots(context))"))
        assertTrue(vm.contains("fileResults = files.await()"))

        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/search/SearchPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("SearchResultKind.FILES -> R.string.search_kind_files"))
        assertTrue(page.contains("item(key = \"section-files\")"))
        assertTrue(page.contains("openFileExternally(fileOpenContext, hit.path)"))
        assertTrue(page.contains("clipboard.setText(AnnotatedString(hit.path))"))
        assertTrue(page.contains("vm.fileResults.isEmpty()"))
    }
}

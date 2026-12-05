package me.rerere.rikkahub.ui.pages.artifact

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Artifacts round - wiring pins for the gallery: the route + drawer entry exist, the VM is
 * registered, the repository is provided, and the preview sheet carries the Save affordance.
 * (Same class of guard as DiDaoProvidersTest: runtime-only wiring must be pinned by a test.)
 */
class ArtifactWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found from ${System.getProperty("user.dir")}")
    }

    @Test
    fun `gallery route drawer VM and repository are wired`() {
        val route = repoFile("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt").readText().replace("\r\n", "\n")
        assertTrue("Screen.Artifacts route", route.contains("data object Artifacts : Screen"))
        assertTrue("route entry", route.contains("entry<Screen.Artifacts>"))
        assertTrue("gallery mounted in Library", route.contains("LibraryPage(initialTab = LibraryTab.Artifacts)"))

        // The sidebar entry is SidebarTest's behaviour test (Library row -> Screen.Library()).

        val vmModule = repoFile("app/src/main/java/me/rerere/rikkahub/di/ViewModelModule.kt").readText().replace("\r\n", "\n")
        assertTrue("VM registered", vmModule.contains("viewModelOf(::ArtifactVM)"))

        val repoModule = repoFile("app/src/main/java/me/rerere/rikkahub/di/RepositoryModule.kt").readText().replace("\r\n", "\n")
        assertTrue("repository provided", repoModule.contains("ArtifactRepository(get())"))
    }

    @Test
    fun `preview sheet saves through the repository`() {
        val sheet = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/components/message/tools/ArtifactPreviewSheet.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue("repository injected", sheet.contains("koinInject<ArtifactRepository>()"))
        assertTrue("save button string", sheet.contains("R.string.artifact_save"))
        assertTrue("save call", sheet.contains("repository.save("))
        // ten-lens 2026-10-12 (R2 P1-1) - actions must wrap; a plain Row put Copy/Share
        // off-screen at 360dp where they were untappable.
        assertTrue("action row must wrap", sheet.contains("FlowRow("))
    }

    @Test
    fun `previewable code blocks save to the gallery`() {
        val block = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/components/richtext/HighlightCodeBlock.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue("saved latch lookup", block.contains("findByContent(code)"))
        assertTrue("save call", block.contains("source = \"chat\","))
        assertTrue(
            "bookmark icons",
            block.contains("HugeIcons.BookmarkAdd01") && block.contains("HugeIcons.BookmarkCheck01"),
        )
    }

    @Test
    fun `webview previews use per-document origins`() {
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/webview/WebViewPage.kt").readText().replace("\r\n", "\n")
        assertTrue("storageHost parameter", page.contains("storageHost: String? = null"))
        assertTrue("per-host base url", page.contains(".rikkahub.local"))
        val gallery = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/artifact/ArtifactPage.kt").readText().replace("\r\n", "\n")
        assertTrue("gallery passes the artifact origin", gallery.contains("storageHost = webViewOriginHost(item.id)"))
        val origin = repoFile("app/src/main/java/me/rerere/rikkahub/ui/components/webview/WebViewOrigin.kt").readText().replace("\r\n", "\n")
        assertTrue("origin helper exists", origin.contains("fun webViewOriginHost"))
        val route = repoFile("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt").readText().replace("\r\n", "\n")
        assertTrue("route carries storageHost", route.contains("WebViewPage(key.url, key.contentId, key.storageHost, key.artifactId)"))
    }

    @Test
    fun `reply previews and artifacts can be saved as a PDF`() {
        // D10: the overflow menu of an app page (not a website) prints it to Documents/Axon.
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/webview/WebViewPage.kt").readText().replace("\r\n", "\n")
        assertTrue("menu item", page.contains("text = { Text(stringResource(R.string.save_as_pdf)) }"))
        assertTrue("only for the app's own pages", page.contains("if (url.isEmpty()) {\n                        AppMenuItem(\n                            text = { Text(stringResource(R.string.save_as_pdf)) }"))
        assertTrue("printed with no dialog", page.contains("me.rerere.rikkahub.data.documents.printWebViewToPdf(context, view, name)"))
        assertTrue("saved in Documents/Axon", page.contains("me.rerere.rikkahub.data.documents.DocOutput.save(context, name, me.rerere.rikkahub.data.documents.DocFormat.PDF, bytes)"))
    }

    @Test
    fun `oversized documents offer share instead of a dead end`() {
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/artifact/ArtifactPage.kt").readText().replace("\r\n", "\n")
        assertTrue("dialog state", page.contains("tooLargeShare = item"))
        assertTrue("share action", page.contains("R.string.artifact_share"))
        assertTrue("share hint string", page.contains("R.string.artifact_too_large_share_hint"))
    }

    @Test
    fun `gallery footer shows storage and offers bulk cleanup`() {
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/artifact/ArtifactPage.kt").readText().replace("\r\n", "\n")
        assertTrue("stats line", page.contains("R.string.artifact_gallery_stats"))
        assertTrue("bulk entry", page.contains("deleteAllUnpinned()"))
        assertTrue("confirm dialog", page.contains("R.string.artifact_delete_unpinned_confirm"))
    }

    @Test
    fun `version history offers compare against the current head`() {
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/artifact/ArtifactPage.kt").readText().replace("\r\n", "\n")
        assertTrue("compare action", page.contains("R.string.artifact_history_compare"))
        assertTrue("diff computation", page.contains("wordDiff("))
        assertTrue("size gate", page.contains("ARTIFACT_DIFF_MAX_CHARS"))
    }

    @Test
    fun `artifact versioning is wired end to end`() {
        val dao = repoFile("app/src/main/java/me/rerere/rikkahub/data/db/dao/ArtifactDAO.kt").readText().replace("\r\n", "\n")
        assertTrue("heads feed", dao.contains("fun listHeads()"))
        assertTrue("light heads feed", dao.contains("fun listHeadsSummaries()"))
        assertTrue("summary size via SQL", dao.contains("length(content) AS contentLength"))
        assertTrue("head lookup", dao.contains("findHeadByChainKey"))
        assertTrue("stable chain key", dao.contains("chain_key = :chainKey"))
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/artifact/ArtifactVM.kt").readText().replace("\r\n", "\n")
        assertTrue("gallery reads light heads", vm.contains("artifactRepository.listHeadsSummaries()"))
        assertTrue("restore wiring", vm.contains("fun restore("))
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/artifact/ArtifactPage.kt").readText().replace("\r\n", "\n")
        assertTrue("history dialog", page.contains("R.string.artifact_history_title"))
        assertTrue("history uses the chain", page.contains("vm.chainOf("))
    }
}

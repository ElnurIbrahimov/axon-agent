package me.rerere.rikkahub.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wiring pins for the UI-tail sweep: localized runs labels (UI-03), the shared Forget
 * wording on memory surfaces (UI-11), 48dp tap targets (UI-12/13), localized viewer
 * strings (UI-14).
 */
class UiTailWiringTest {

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
    fun `search runs arm uses the shared localized helpers`() {
        val search = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/pages/search/SearchPage.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(search.contains("agentRunKindLabel(run.kind)"))
        assertTrue(search.contains("agentRunStatusLabel(run.status)"))
        val runs = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/pages/runs/RunsPage.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(runs.contains("internal fun agentRunKindLabel(kindWire: String?)"))
        assertTrue(runs.contains("internal fun agentRunStatusLabel(statusWire: String?)"))
    }

    @Test
    fun `memory surfaces share the Forget wording`() {
        val page = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/AssistantMemoryPage.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(page.contains("R.string.memory_recall_forget"))
        val sheet = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/MemoryDetailSheet.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(sheet.contains("R.string.memory_recall_forget"))
        assertTrue(!sheet.contains("onForget(live) }) {\n                    Text(stringResource(R.string.assistant_page_delete))") &&
            !sheet.contains("onForget(live) }) {\n                    Text(stringResource(R.string.assistant_page_delete))") )
    }

    @Test
    fun `tap targets meet the 48dp floor`() {
        val block = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/components/richtext/HighlightCodeBlock.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(block.contains("minimumInteractiveComponentSize()"))
        // The sidebar's tap targets are measured by SidebarTest.
    }

    @Test
    fun `webview viewer strings are localized in both locales`() {
        val viewer = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/pages/webview/WebViewPage.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(!viewer.contains("Text(\"Open in Browser\")"))
        assertTrue(!viewer.contains("Text(\"Console Logs\")"))
        assertTrue(viewer.contains("R.string.webview_open_in_browser"))
        assertTrue(viewer.contains("R.string.webview_console_logs"))
        assertTrue(viewer.contains("R.string.webview_no_console_messages"))
        for (locale in listOf("values", "values-zh")) {
            val strings = repoFile("app/src/main/res/$locale/strings.xml").readText().replace("\r\n", "\n")
            for (key in listOf("webview_open_in_browser", "webview_console_logs", "webview_no_console_messages")) {
                assertTrue("$locale $key", strings.contains("name=\"$key\""))
            }
        }
    }

    @Test
    fun `today refreshes once per visit and its fewer-of-these set updates atomically`() {
        // The page refreshes on every resume, the first one included: the view model's own
        // refresh at creation ran every scan twice on each visit. "Fewer of these?" is written by
        // the refresh's parallel loads too, so a read-then-write could drop one of them.
        val vm = me.rerere.rikkahub.testsupport.SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/today/TodayVM.kt")
        val init = vm.substringAfter("    init {\n").substringBefore("\n    }\n")
        assertTrue(init, !me.rerere.rikkahub.testsupport.SourcePin.contains(init, "refresh()"))
        val page = me.rerere.rikkahub.testsupport.SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/today/TodayPage.kt")
        assertTrue(me.rerere.rikkahub.testsupport.SourcePin.contains(page, "LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refresh() }"))
        assertTrue("_askFewer is only written through update", !me.rerere.rikkahub.testsupport.SourcePin.contains(vm, "_askFewer.value ="))
    }

    @Test
    fun `the model picker's provider pills follow the current positions, not the first composition's`() {
        // The effect lives as long as the list; reading providerPositions / providers there kept
        // the first composition's, so after a search the pill tracked the wrong provider.
        val effect = me.rerere.rikkahub.testsupport.SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/components/ai/ModelList.kt")
            .substringAfter("LaunchedEffect(lazyListState) {").substringBefore("if (providers.size > 1)")
        assertTrue(effect, effect.contains("pillIndexFor(index, latestPositions, latestProviders.map { it.id })") && !effect.contains("providerPositions") && !effect.contains(" providers.map"))
    }
}

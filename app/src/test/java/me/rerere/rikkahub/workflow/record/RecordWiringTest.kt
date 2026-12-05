package me.rerere.rikkahub.workflow.record

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** SOTA plan 5.3 - recorder wiring: service tap, config events, UI entry, persistence. */
class RecordWiringTest {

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
    fun `service taps the recorder and the config delivers click-text-scroll events`() {
        val svc = read("app/src/main/java/me/rerere/rikkahub/service/RikkaAccessibilityService.kt")
        assertTrue(svc.contains("ScreenRecorder.captureEvent(event)"))
        val cfg = read("app/src/main/res/xml/accessibility_service_config.xml")
        assertTrue(cfg.contains("typeViewClicked"))
        assertTrue(cfg.contains("typeViewTextChanged"))
        assertTrue(cfg.contains("typeViewScrolled"))
        // View ids are not reported by default: without the flag no locator or recorded field had one.
        assertTrue(cfg.contains("flagReportViewIds"))
    }

    @Test
    fun `screen offers start-stop, the banner, and the review sheet`() {
        val screen = read("app/src/main/java/me/rerere/rikkahub/workflow/ui/WorkflowsScreen.kt")
        assertTrue(screen.contains("ScreenRecorder.start(ctx)"))
        assertTrue(screen.contains("RecordingBanner("))
        assertTrue(screen.contains("RecordWorkflowSheet("))
        assertTrue(screen.contains("vm.saveRecorded(definition)"))
        val vm = read("app/src/main/java/me/rerere/rikkahub/workflow/ui/WorkflowsViewModel.kt")
        assertTrue(vm.contains("suspend fun saveRecorded("))
        assertTrue(vm.contains("suspend fun authoringAssistantId()"))
    }

    @Test
    fun `strings exist in both locales`() {
        for (locale in listOf("values", "values-zh")) {
            val strings = read("app/src/main/res/$locale/strings.xml")
            for (key in listOf(
                "record_start", "record_default_name", "record_recording", "record_stop", "record_needs_a11y",
                "record_sheet_title", "record_summary", "record_empty", "record_save", "record_discard", "record_saved",
            )) {
                assertTrue("$locale $key", strings.contains("name=\"$key\""))
            }
        }
    }
}

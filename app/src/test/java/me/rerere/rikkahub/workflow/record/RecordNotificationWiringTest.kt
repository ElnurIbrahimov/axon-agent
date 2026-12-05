package me.rerere.rikkahub.workflow.record

import java.io.File
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-10 program Phase 4 - recorder notification wiring: ongoing notification with a
 * stop-and-review tap, claim-based handoff, and the deep-link branch.
 */
class RecordNotificationWiringTest {

    @After
    fun tearDown() {
        ScreenRecorder.stop()
    }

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
    fun `review claim is one-shot`() {
        ScreenRecorder.requestStopAndReview()
        assertTrue(ScreenRecorder.claimReview())
        assertFalse(ScreenRecorder.claimReview())
        ScreenRecorder.start()
        assertFalse(ScreenRecorder.claimReview())
    }

    @Test
    fun `notification, action and claim are wired end to end`() {
        val notifier = read("app/src/main/java/me/rerere/rikkahub/workflow/record/RecordNotifier.kt")
        assertTrue(notifier.contains("SCREEN_RECORDER_NOTIFICATION_CHANNEL_ID"))
        assertTrue(notifier.contains("ACTION_OPEN_RECORD_REVIEW"))
        assertTrue(notifier.contains("setOngoing(true)"))

        val app = read("app/src/main/java/me/rerere/rikkahub/AxonApp.kt")
        assertTrue(app.contains("SCREEN_RECORDER_NOTIFICATION_CHANNEL_ID = \"screen_recorder\""))
        assertTrue(app.contains("createNotificationChannel(screenRecorderChannel)"))

        val route = read("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt")
        assertTrue(route.contains("ACTION_OPEN_RECORD_REVIEW"))
        assertTrue(route.contains("ScreenRecorder.requestStopAndReview()"))

        val screen = read("app/src/main/java/me/rerere/rikkahub/workflow/ui/WorkflowsScreen.kt")
        assertTrue(screen.contains("ScreenRecorder.claimReview()"))
        assertTrue(screen.contains("ScreenRecorder.start(ctx)"))

        val recorder = read("app/src/main/java/me/rerere/rikkahub/workflow/record/ScreenRecorder.kt")
        assertTrue(recorder.contains("fun requestStopAndReview()"))
        assertTrue(recorder.contains("RecordNotifier.update(current.size + 1)"))

        for (locale in listOf("values", "values-zh")) {
            val strings = read("app/src/main/res/$locale/strings.xml")
            for (key in listOf("record_notif_title", "record_notif_text")) {
                assertTrue("$locale $key", strings.contains("name=\"$key\""))
            }
        }
    }
}

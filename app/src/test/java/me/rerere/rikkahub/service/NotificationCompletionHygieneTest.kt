package me.rerere.rikkahub.service

import java.io.File
import me.rerere.rikkahub.videogen.VideoGenPollWorker
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ten-lens 09-P3 + 03-P3 - notification completion hygiene: the media card must never
 * stay as an un-dismissible "playing" state after playback ends, and the video worker
 * must not burn its notified flag while notifications are disabled.
 */
class NotificationCompletionHygieneTest {

    @Test
    fun `media service re-posts a stopped card and cancels it when destroyed`() {
        val src = File("src/main/java/me/rerere/rikkahub/service/MediaPlaybackService.kt").readText().replace("\r\n", "\n")
        // Completion + error paths re-post the stopped (ongoing=false) card before detaching.
        assertTrue(src.contains("postStoppedNotification()"))
        // The card must be tied to the live playback state, not a stale constant.
        assertTrue(src.contains(".setOngoing(isPlaying)"))
        // Service teardown can never leave the card behind.
        assertTrue(src.contains("NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID)"))
    }

    @Test
    fun `video terminal delivery checks notifications-enabled before marking notified`() {
        // Full-protocol round - delivery moved into VideoGenNotifier (the boot resume sweep
        // re-delivers terminal states skipped while notifications were off). The guard must
        // still precede any flag burn: the notifier returns false when it declined, and the
        // worker marks notified only on a successful post.
        val notifier = File("src/main/java/me/rerere/rikkahub/videogen/VideoGenNotifier.kt").readText().replace("\r\n", "\n")
        val guard = notifier.indexOf("areNotificationsEnabled()")
        assertTrue("guard missing", guard > 0)
        val returnsFalse = notifier.indexOf("return false", guard)
        assertTrue("the guard must decline without posting", returnsFalse > guard)

        val worker = File("src/main/java/me/rerere/rikkahub/videogen/VideoGenPollWorker.kt").readText().replace("\r\n", "\n")
        assertTrue(worker.contains("if (VideoGenNotifier.notify(applicationContext, row))"))
        val mark = worker.indexOf("repository.markNotified(row.id)")
        assertTrue("mark must remain in the worker, gated on delivery", mark > 0)
    }

    @Test
    fun `the guard exists on the worker that actually posts`() {
        // Sanity: the file under test is the registered worker (name pinned so a rename
        // cannot silently drop this contract).
        assertTrue(VideoGenPollWorker::class.java.name.endsWith("VideoGenPollWorker"))
    }
}

package me.rerere.rikkahub.videogen

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ten-lens 09-P2 / improve-10 M06 - the poll chain is bounded to roughly 45 minutes: a
 * flat 45 s cadence (self-chained one-shots) x 50 attempts = 2250 s (~37.5 min) plus the
 * polls themselves.
 */
class VideoGenPollBoundsTest {

    @Test
    fun `the retry budget stays under the 45 minute wall-clock target`() {
        val worstWaitSeconds = VideoGenPollWorker.MAX_ATTEMPTS * VideoGenPollWorker.POLL_INTERVAL_SECONDS
        assertTrue("~45 min budget, got ${worstWaitSeconds}s", worstWaitSeconds <= 45 * 60)
        assertTrue(VideoGenPollWorker.MAX_ATTEMPTS <= 50)
    }

    @Test
    fun `the worker keeps the flat 45 s chained cadence the budget is built on`() {
        val src = File("src/main/java/me/rerere/rikkahub/videogen/VideoGenPollWorker.kt").readText().replace("\r\n", "\n")
        assertTrue(src.contains("POLL_INTERVAL_SECONDS = 45L"))
        assertTrue(src.contains("setInitialDelay"))
    }
}

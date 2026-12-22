package me.rerere.rikkahub.videogen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** When a paid video is asked about: often at first, then rarely, and for a whole day. */
class VideoGenPollBoundsTest {

    private val minute = 60_000L
    private val hour = 60 * minute

    @Test
    fun `quick polls for about 40 minutes, then one every 15 minutes, then none after a day`() {
        for ((attempt, ageMs, seconds) in listOf(
            Triple(0, 0L, 45L),
            Triple(49, 40 * minute, 45L),
            Triple(50, 40 * minute, 900L),
            Triple(50, 1 * minute, 900L),
            Triple(5_000, 24 * hour - 1, 900L),
            // A phone that was offline: few polls spent, and the job is hours old.
            Triple(3, 20 * hour, 45L),
            Triple(0, 24 * hour, null),
            Triple(50, 72 * hour, null),
            // The phone's clock was set back after the job started.
            Triple(0, -5 * hour, 45L),
        )) {
            assertEquals("poll $attempt at $ageMs ms", seconds, nextVideoPollSeconds(attempt, ageMs))
        }
    }

    @Test
    fun `the quick polls cover about 40 minutes`() {
        assertEquals(37L, VIDEO_FAST_POLLS * VIDEO_FAST_POLL_SECONDS / 60)
        assertNull(nextVideoPollSeconds(attempt = 0, ageMs = VIDEO_GIVE_UP_MS))
    }
}

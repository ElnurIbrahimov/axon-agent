package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Wave 2 (Z1-C C2): Snooze on a to-do's ring, or on the grouped nudge, used to push it three hours
 * out whatever the hour, and his own to-do rings with sound at its time: Snooze at 21:30 rang at
 * 00:30. A snooze that would land outside 08:00-22:00 now goes to the next 08:00.
 */
class CommitmentSnoozeTest {

    private val zone = ZoneId.of("Asia/Baku")

    private fun at(day: Int, hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(2026, 12, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `snooze at 21 30 lands at 08 00 the next morning`() {
        assertEquals(at(6, 8), snoozeUntil(at(5, 21, 30), zone))
    }

    @Test
    fun `a daytime snooze is three hours as before`() {
        assertEquals(at(5, 13), snoozeUntil(at(5, 10), zone))
        // Landing on 21:59 is still inside the day.
        assertEquals(at(5, 21, 59), snoozeUntil(at(5, 18, 59), zone))
    }

    @Test
    fun `a snooze landing at 22 00 or after midnight waits for 08 00`() {
        assertEquals(at(6, 8), snoozeUntil(at(5, 19), zone))
        assertEquals(at(6, 8), snoozeUntil(at(5, 23, 30), zone))
        assertEquals(at(6, 8), snoozeUntil(at(6, 2), zone))
        // 05:00 + 3 h is 08:00: the morning itself.
        assertEquals(at(6, 8), snoozeUntil(at(6, 5), zone))
    }
}

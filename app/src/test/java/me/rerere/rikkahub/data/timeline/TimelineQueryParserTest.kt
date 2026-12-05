package me.rerere.rikkahub.data.timeline

import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Truth table for the natural time parser. `now` and the zone are injected so every
 * branch is deterministic; no clock or locale of the test machine leaks in.
 */
class TimelineQueryParserTest {

    private val zone: ZoneId = ZoneId.of("UTC")
    private val now: Long = ZonedDateTime.of(2026, 7, 15, 12, 0, 0, 0, zone).toInstant().toEpochMilli()

    private fun start(y: Int, m: Int, d: Int): Long =
        LocalDate.of(y, m, d).atStartOfDay(zone).toInstant().toEpochMilli()

    @Test
    fun `single-day phrases`() {
        assertEquals(TimeRange(start(2026, 7, 15), start(2026, 7, 16)), parseTimelineRange("today", now, zone))
        assertEquals(TimeRange(start(2026, 7, 14), start(2026, 7, 15)), parseTimelineRange("yesterday", now, zone))
    }

    @Test
    fun `week phrases use the calendar week`() {
        // 2026-07-15 is a Wednesday; current week Mon = Jul 13; previous week Mon = Jul 6.
        assertEquals(TimeRange(start(2026, 7, 13), start(2026, 7, 20)), parseTimelineRange("this week", now, zone))
        assertEquals(TimeRange(start(2026, 7, 6), start(2026, 7, 13)), parseTimelineRange("last week", now, zone))
    }

    @Test
    fun `month phrases`() {
        assertEquals(TimeRange(start(2026, 7, 1), start(2026, 8, 1)), parseTimelineRange("this month", now, zone))
        assertEquals(TimeRange(start(2026, 6, 1), start(2026, 7, 1)), parseTimelineRange("last month", now, zone))
        assertEquals(TimeRange(start(2026, 6, 1), start(2026, 7, 1)), parseTimelineRange("in june", now, zone))
        assertEquals(TimeRange(start(2025, 6, 1), start(2025, 7, 1)), parseTimelineRange("june 2025", now, zone))
        assertEquals(TimeRange(start(2026, 12, 1), start(2027, 1, 1)), parseTimelineRange("dec", now, zone))
    }

    @Test
    fun `no range returns null`() {
        assertNull(parseTimelineRange("meeting notes", now, zone))
        assertNull(parseTimelineRange("", now, zone))
    }

    @Test
    fun `remainder strips range tokens only`() {
        assertEquals("meeting notes", queryRemainder("june meeting notes"))
        assertEquals("standup", queryRemainder("today standup"))
        assertEquals("", queryRemainder("last week"))
    }

    @Test
    fun `event matching combines range and free text`() {
        val inJune = TimelineEvent("e1", TimelineKind.CHAT, "Standup notes", "", start(2026, 6, 10), TimelineTarget.Memory)
        val inJuly = inJune.copy(id = "e2", timestampMs = start(2026, 7, 10))
        assertTrue(matchesTimelineQuery(inJune, "june standup", parseTimelineRange("june", now, zone)))
        assertTrue(!matchesTimelineQuery(inJuly, "june standup", parseTimelineRange("june", now, zone)))
        assertTrue(!matchesTimelineQuery(inJune, "june retro", parseTimelineRange("june", now, zone)))
    }
}

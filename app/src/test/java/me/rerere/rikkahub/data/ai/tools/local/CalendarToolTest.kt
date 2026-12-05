package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Brief round — pure-JVM coverage for the restored calendar_query tool: accepted time
 * formats, preset window math, and the "explicit begin means until-now" end contract
 * (upstream fell back to the preset there, which produced empty windows).
 */
class CalendarToolTest {

    private val zone = ZoneId.of("Asia/Baku")

    // --- parseCalendarTime -----------------------------------------------------------

    @Test
    fun `epoch millis parse`() {
        val parsed = parseCalendarTime("1770000000000", zone)
        assertEquals(1770000000000L, parsed.toInstant().toEpochMilli())
    }

    @Test
    fun `plain date parses to start of day`() {
        val parsed = parseCalendarTime("2026-10-04", zone)
        assertEquals(ZonedDateTime.of(2026, 10, 4, 0, 0, 0, 0, zone), parsed)
    }

    @Test
    fun `local date-time parses in the device zone`() {
        val parsed = parseCalendarTime("2026-10-04T09:30:00", zone)
        assertEquals(ZonedDateTime.of(2026, 10, 4, 9, 30, 0, 0, zone), parsed)
    }

    @Test
    fun `offset date-time converts to the device zone`() {
        val parsed = parseCalendarTime("2026-10-04T09:30:00+02:00", zone)
        assertEquals(ZonedDateTime.of(2026, 10, 4, 11, 30, 0, 0, zone), parsed)
    }

    @Test
    fun `invalid format throws with a readable message`() {
        val ex = assertThrows(IllegalStateException::class.java) { parseCalendarTime("not a date", zone) }
        assertTrue(ex.message!!.contains("Invalid time format"))
    }

    // --- preset windows --------------------------------------------------------------

    @Test
    fun `today preset spans the current day`() {
        val now = ZonedDateTime.of(2026, 10, 4, 15, 30, 0, 0, zone)
        val start = calendarRangeStart(null, "today", zone, now)
        val end = calendarRangeEnd(null, null, "today", start, zone, now)
        assertEquals(ZonedDateTime.of(2026, 10, 4, 0, 0, 0, 0, zone), start)
        assertEquals(ZonedDateTime.of(2026, 10, 5, 0, 0, 0, 0, zone), end)
    }

    @Test
    fun `week preset starts on Monday`() {
        val now = ZonedDateTime.of(2026, 10, 4, 15, 30, 0, 0, zone) // Sunday
        val start = calendarRangeStart(null, "week", zone, now)
        val end = calendarRangeEnd(null, null, "week", start, zone, now)
        assertEquals(DayOfWeek.MONDAY, start.dayOfWeek)
        assertEquals(ZonedDateTime.of(2026, 9, 28, 0, 0, 0, 0, zone), start)
        assertEquals(start.plusDays(7), end)
    }

    @Test
    fun `month preset starts on the first`() {
        val now = ZonedDateTime.of(2026, 10, 4, 15, 30, 0, 0, zone)
        val start = calendarRangeStart(null, "month", zone, now)
        val end = calendarRangeEnd(null, null, "month", start, zone, now)
        assertEquals(ZonedDateTime.of(2026, 10, 1, 0, 0, 0, 0, zone), start)
        assertEquals(start.plusMonths(1), end)
    }

    @Test
    fun `explicit begin without end reads until now`() {
        val now = ZonedDateTime.of(2026, 10, 4, 15, 30, 0, 0, zone)
        val start = calendarRangeStart("2026-10-01", "today", zone, now)
        val end = calendarRangeEnd(null, "2026-10-01", "today", start, zone, now)
        assertEquals(ZonedDateTime.of(2026, 10, 1, 0, 0, 0, 0, zone), start)
        assertEquals(now, end)
    }

    @Test
    fun `explicit end wins over the begin fallback`() {
        val now = ZonedDateTime.of(2026, 10, 4, 15, 30, 0, 0, zone)
        val start = calendarRangeStart(null, "today", zone, now)
        val end = calendarRangeEnd("2026-10-20", "2026-10-01", "today", start, zone, now)
        assertEquals(ZonedDateTime.of(2026, 10, 20, 0, 0, 0, 0, zone), end)
    }
}

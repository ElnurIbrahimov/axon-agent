package me.rerere.rikkahub.ui.pages.chat

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatDatePresentationTest {

    private val today = LocalDate.of(2026, 10, 21)

    @Test
    fun `empty dates produce no separators`() {
        assertTrue(dateSeparatorDates(emptyList()).isEmpty())
    }

    @Test
    fun `first group always gets a separator`() {
        val dates = listOf(today, today)
        assertEquals(listOf(today, null), dateSeparatorDates(dates))
    }

    @Test
    fun `same day suppresses duplicates`() {
        val dates = List(5) { today }
        assertEquals(listOf(today, null, null, null, null), dateSeparatorDates(dates))
    }

    @Test
    fun `non-monotonic dates repeat at each transition`() {
        val a = LocalDate.of(2026, 10, 20)
        val b = today
        assertEquals(listOf(a, null, b, a), dateSeparatorDates(listOf(a, a, b, a)))
    }

    @Test
    fun `today and yesterday use their labels`() {
        val locale = Locale.US
        assertEquals("Today", chatDateLabel(today, today, locale, "Today", "Yesterday"))
        assertEquals(
            "Yesterday",
            chatDateLabel(today.minusDays(1), today, locale, "Today", "Yesterday"),
        )
    }

    @Test
    fun `older and future dates use absolute labels with a year`() {
        val locale = Locale.US
        val older = chatDateLabel(LocalDate.of(2025, 1, 2), today, locale, "Today", "Yesterday")
        val future = chatDateLabel(LocalDate.of(2026, 12, 31), today, locale, "Today", "Yesterday")
        assertTrue("year included: $older", older.contains("2025"))
        assertTrue("year included: $future", future.contains("2026"))
    }

    @Test
    fun `absolute label honours the requested locale`() {
        val german = chatDateLabel(
            LocalDate.of(2025, 1, 2),
            today,
            Locale.GERMANY,
            "Heute",
            "Gestern",
        )
        assertTrue("German date keeps the year: $german", german.contains("2025"))
        assertTrue("German numeric date differs from en-US prose: $german", german.contains("."))
    }

    @Test
    fun `next midnight delay is positive and under a day`() {
        val zone = ZoneId.of("UTC")
        val now = Instant.parse("2026-10-21T12:00:00Z")
        val delay = nextChatDateRefreshDelayMillis(now, zone)
        assertEquals(12L * 60 * 60 * 1000, delay)
        assertTrue(delay in 1..(24L * 60 * 60 * 1000))
        // At the boundary it must still be positive, never zero/negative.
        val midnight = Instant.parse("2026-10-21T00:00:00Z")
        assertTrue(nextChatDateRefreshDelayMillis(midnight, zone) >= 1L)
    }

    @Test
    fun `a date-separator-only helper never drops the first date`() {
        val dates = listOf(today.minusDays(1), today.minusDays(1), today)
        val separators = dateSeparatorDates(dates)
        assertEquals(today.minusDays(1), separators.first())
        assertNull(separators[1])
        assertEquals(today, separators[2])
    }
}

package me.rerere.rikkahub.ui.components.ui

import java.time.DayOfWeek
import java.time.LocalDate
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The decisions behind the kit's swipe deck, check, charts and dates (no drawing involved). */
class AppKitLogicTest {

    private lateinit var savedLocale: Locale

    @Before
    fun saveLocale() {
        savedLocale = Locale.getDefault()
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(savedLocale)
    }

    // The swipe deck.

    @Test
    fun `a sideways pull past the threshold answers right or left`() {
        assertEquals(DeckSwipe.Right, deckSwipeDecision(dx = 140f, dy = 10f, width = 300f, height = 200f, canSkip = true))
        assertEquals(DeckSwipe.Left, deckSwipeDecision(dx = -140f, dy = -10f, width = 300f, height = 200f, canSkip = true))
    }

    @Test
    fun `a short pull springs back unless it was flung`() {
        assertNull(deckSwipeDecision(dx = 60f, dy = 0f, width = 300f, height = 200f, canSkip = true))
        assertEquals(
            DeckSwipe.Right,
            deckSwipeDecision(dx = 60f, dy = 0f, width = 300f, height = 200f, canSkip = true, vx = 3000f),
        )
        // A fling with almost no pull is a tap gone wrong, not an answer.
        assertNull(deckSwipeDecision(dx = 10f, dy = 0f, width = 300f, height = 200f, canSkip = true, vx = 3000f))
    }

    @Test
    fun `up skips only on a card that can be skipped`() {
        assertEquals(DeckSwipe.Up, deckSwipeDecision(dx = 5f, dy = -120f, width = 300f, height = 200f, canSkip = true))
        assertNull(deckSwipeDecision(dx = 5f, dy = -120f, width = 300f, height = 200f, canSkip = false))
        // Down is never an answer.
        assertNull(deckSwipeDecision(dx = 5f, dy = 150f, width = 300f, height = 200f, canSkip = true))
    }

    @Test
    fun `an unmeasured card decides nothing`() {
        assertNull(deckSwipeDecision(dx = 500f, dy = 0f, width = 0f, height = 0f, canSkip = true))
    }

    @Test
    fun `a stamp inks in with the pull and is full at the threshold`() {
        assertEquals(0f, stampShare(pull = -50f, extent = 300f, threshold = SIDE_THRESHOLD), 0f)
        assertEquals(0.5f, stampShare(pull = 52.5f, extent = 300f, threshold = SIDE_THRESHOLD), 0.001f)
        assertEquals(1f, stampShare(pull = 400f, extent = 300f, threshold = SIDE_THRESHOLD), 0f)
    }

    // The strike-through.

    @Test
    fun `the strike fills the lines in reading order`() {
        assertEquals(listOf(0f, 0f), strikeSegments(listOf(100f, 50f), 0f))
        assertEquals(listOf(75f, 0f), strikeSegments(listOf(100f, 50f), 0.5f))
        assertEquals(listOf(100f, 20f), strikeSegments(listOf(100f, 50f), 0.8f))
        assertEquals(listOf(100f, 50f), strikeSegments(listOf(100f, 50f), 1f))
    }

    // The charts.

    @Test
    fun `the ring and bars show a sliver for a tiny score and nothing for none`() {
        assertEquals(0f, ringSweep(null), 0f)
        assertEquals(0f, ringSweep(0f), 0f)
        assertEquals(4f, ringSweep(0.001f), 0f)
        assertEquals(270f, ringSweep(0.75f), 0.001f)
        assertEquals(360f, ringSweep(1.4f), 0f)
        assertEquals(0f, barFill(null), 0f)
        assertEquals(0.03f, barFill(0.01f), 0f)
        assertEquals(1f, barFill(2f), 0f)
    }

    @Test
    fun `bar shares are against the largest and keep the gaps`() {
        assertEquals(listOf(0.5f, null, 1f, 0f), barShares(listOf(2.0, null, 4.0, 0.0)))
        assertEquals(listOf(0f, null), barShares(listOf(0.0, null)))
    }

    @Test
    fun `calibration dots grow by area with their guesses`() {
        assertEquals(1f, calibrationDotRadius(40, 40), 0f)
        assertEquals(0.5f, calibrationDotRadius(10, 40), 0.001f)
        assertEquals(0.35f, calibrationDotRadius(1, 400), 0f)
        assertEquals(0.35f, calibrationDotRadius(0, 0), 0f)
    }

    @Test
    fun `the heatmap shows only whole weeks that fit`() {
        // 11 + 2 per column: 25 columns need 25 * 13 - 2 = 323.
        assertEquals(25, heatmapWeeksThatFit(widthPx = 323f, cellPx = 11f, gapPx = 2f, maxWeeks = 53))
        assertEquals(24, heatmapWeeksThatFit(widthPx = 322f, cellPx = 11f, gapPx = 2f, maxWeeks = 53))
        assertEquals(53, heatmapWeeksThatFit(widthPx = 5000f, cellPx = 11f, gapPx = 2f, maxWeeks = 53))
        assertEquals(1, heatmapWeeksThatFit(widthPx = 0f, cellPx = 11f, gapPx = 2f, maxWeeks = 53))
    }

    @Test
    fun `the last heatmap column holds today and every column starts on a Sunday`() {
        val today = LocalDate.of(2026, 11, 23) // a Monday
        val first = heatmapFirstWeek(today, weeks = 25)
        assertEquals(DayOfWeek.SUNDAY, first.dayOfWeek)
        val lastStart = first.plusWeeks(24)
        assertTrue(!today.isBefore(lastStart) && today.isBefore(lastStart.plusDays(7)))
    }

    @Test
    fun `month names never crowd or get cut at the left edge`() {
        // From Sunday 7 Jun 2026: June has started, and July starts in column 3 (the week of 1 Jul).
        val first = LocalDate.of(2026, 6, 7)
        val marks = heatmapMonthMarks(first, weeks = 12)
        // July's name is 3 columns away, room enough, so June's name takes the first column.
        assertEquals(0 to first, marks.first())
        marks.zipWithNext().forEach { (a, b) -> assertTrue("$a and $b crowd", b.first - a.first >= 3) }
        // Every later mark is the week a month starts.
        marks.drop(1).forEach { (_, date) -> assertEquals(1, date.dayOfMonth) }
        // A month starting in the second column takes the place of the first column's name.
        val close = heatmapMonthMarks(LocalDate.of(2026, 6, 21), weeks = 12)
        assertEquals(1, close.first().second.dayOfMonth)
    }

    @Test
    fun `heat levels follow the quartiles of active days`() {
        val levels = heatLevels(listOf(0, 1, 2, 3, 4, 5, 6, 7, 8))
        assertEquals(0, heatLevel(0, levels))
        assertEquals(1, heatLevel(1, levels))
        assertEquals(4, heatLevel(100, levels))
        // No active day at all: the defaults keep 1 as the lowest level.
        assertEquals(1, heatLevel(1, heatLevels(emptyList())))
    }

    // Dates.

    @Test
    fun `days read like a person writes them`() {
        Locale.setDefault(Locale.UK)
        val today = LocalDate.of(2026, 11, 23)
        assertEquals("3 Mar", humanDay(LocalDate.of(2026, 3, 3), today))
        assertTrue(humanDay(LocalDate.of(2025, 3, 3), today).contains("2025"))
        assertEquals("3 Mar", humanDay("2026-03-03", today))
        assertEquals("not a date", humanDay("not a date", today))
        Locale.setDefault(Locale.US)
        assertEquals("Mar 3", humanDay(LocalDate.of(2026, 3, 3), today))
    }
}

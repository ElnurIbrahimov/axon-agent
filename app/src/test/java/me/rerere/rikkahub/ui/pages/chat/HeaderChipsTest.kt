package me.rerere.rikkahub.ui.pages.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-10-10 program Phase 5 - header chip priority truth table. */
class HeaderChipsTest {

    @Test
    fun `narrow widths drop the week chip, then the meter`() {
        // >= 420: everything that exists shows.
        assertTrue(headerChipVisibility(480, hasMeter = true).showWeek)
        assertTrue(headerChipVisibility(420, hasMeter = true).showMeter)
        // 360..419: week yields, meter survives (a test phone is 360dp).
        val s22 = headerChipVisibility(360, hasMeter = true)
        assertFalse(s22.showWeek)
        assertTrue(s22.showMeter)
        // < 360: only the model + 5h remain.
        val tiny = headerChipVisibility(320, hasMeter = true)
        assertFalse(tiny.showWeek)
        assertFalse(tiny.showMeter)
        // meter absent stays absent.
        assertFalse(headerChipVisibility(480, hasMeter = false).showMeter)
    }

    @Test
    fun `fiveHourOnly keeps the 5h segment`() {
        assertEquals("5h 100%", fiveHourOnly("5h 100% \u00b7 wk 100%"))
        assertEquals("5h 62%", fiveHourOnly("5h 62% \u00b7 wk 91%"))
        assertEquals("solo", fiveHourOnly("solo"))
    }
}

package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RunLatenessTest {

    private val slot = 1_000_000_000L

    @Test
    fun `a run five or more minutes after its slot is late`() {
        assertEquals(12L, runLateMinutes(slot, slot + 12 * 60_000L, "success"))
        assertNull("on time", runLateMinutes(slot, slot + 4 * 60_000L, "success"))
        assertNull("skips never ran", runLateMinutes(slot, slot + 60 * 60_000L, "skipped_quiet"))
        assertNull(runLateMinutes(slot, slot + 60 * 60_000L, "concurrent_skip"))
    }

    @Test
    fun `lateness reads in minutes then hours`() {
        assertEquals("12m", formatLateness(12))
        assertEquals("2h 5m", formatLateness(125))
    }
}

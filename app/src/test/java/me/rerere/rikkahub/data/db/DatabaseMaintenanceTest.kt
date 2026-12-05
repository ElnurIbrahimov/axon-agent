package me.rerere.rikkahub.data.db

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-03 perf round - the due-gate that keeps [DatabaseMaintenance.runIfDue] to at
 * most one WAL checkpoint per day.
 */
class DatabaseMaintenanceTest {

    @Test
    fun `runs on first boot when no marker exists`() {
        // missing marker is read as 0
        assertTrue(DatabaseMaintenance.isDue(lastRunMs = 0L, nowMs = 1_000L, intervalMs = 500L))
    }

    @Test
    fun `skips inside the interval`() {
        val now = 10_000_000L
        assertFalse(
            DatabaseMaintenance.isDue(lastRunMs = now - 60_000L, nowMs = now, intervalMs = 24L * 60 * 60 * 1000)
        )
    }

    @Test
    fun `runs once the interval has elapsed`() {
        val day = 24L * 60 * 60 * 1000
        val now = 10L * day
        assertTrue(DatabaseMaintenance.isDue(lastRunMs = now - day, nowMs = now, intervalMs = day))
    }

    @Test
    fun `boundary is inclusive`() {
        assertTrue(DatabaseMaintenance.isDue(lastRunMs = 0L, nowMs = 1_000L, intervalMs = 1_000L))
    }

    @Test
    fun `default interval is one day`() {
        val day = 24L * 60 * 60 * 1000
        assertFalse(DatabaseMaintenance.isDue(lastRunMs = 0L, nowMs = day - 1, intervalMs = DatabaseMaintenance.DEFAULT_INTERVAL_MS))
        assertTrue(DatabaseMaintenance.isDue(lastRunMs = 0L, nowMs = day, intervalMs = DatabaseMaintenance.DEFAULT_INTERVAL_MS))
    }
}

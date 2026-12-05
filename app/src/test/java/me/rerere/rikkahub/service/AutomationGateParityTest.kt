package me.rerere.rikkahub.service

import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * audit-2026-10-25 0.2 - the global automation pause and quiet hours were honoured by the cron
 * scheduler only. `WorkflowEngine.fire` never consulted them, so "pause all automations" paused
 * cron jobs and left every workflow running.
 *
 * Both surfaces now share this one pure decision, so they cannot drift again.
 */
class AutomationGateParityTest {

    private val zone: ZoneId = ZoneId.of("Asia/Baku")

    private fun hourMs(hour: Int): Long {
        // 2026-10-25 12:00 local, then move to the requested hour.
        val noon = java.time.ZonedDateTime.of(2026, 10, 25, 12, 0, 0, 0, zone).toInstant().toEpochMilli()
        return noon + (hour - 12) * 3_600_000L
    }

    @Test
    fun `a live pause skips the fire`() {
        assertEquals(
            AutomationSkip.PAUSED,
            automationSkipReason(
                nowMs = hourMs(14),
                pausedUntilMs = hourMs(16),
                quietStartHour = null,
                quietEndHour = null,
                zone = zone,
            ),
        )
    }

    @Test
    fun `an expired pause does not skip`() {
        assertNull(
            automationSkipReason(
                nowMs = hourMs(17),
                pausedUntilMs = hourMs(16),
                quietStartHour = null,
                quietEndHour = null,
                zone = zone,
            ),
        )
    }

    @Test
    fun `a quiet window skips inside and not outside`() {
        val inside = automationSkipReason(
            nowMs = hourMs(2),
            pausedUntilMs = 0L,
            quietStartHour = 23,
            quietEndHour = 7,
            zone = zone,
        )
        assertEquals(AutomationSkip.QUIET, inside)

        assertNull(
            automationSkipReason(
                nowMs = hourMs(12),
                pausedUntilMs = 0L,
                quietStartHour = 23,
                quietEndHour = 7,
                zone = zone,
            ),
        )
    }

    @Test
    fun `pause outranks quiet`() {
        // Both gates apply: the pause is the reason reported, because it is the stronger signal.
        assertEquals(
            AutomationSkip.PAUSED,
            automationSkipReason(
                nowMs = hourMs(2),
                pausedUntilMs = hourMs(6),
                quietStartHour = 23,
                quietEndHour = 7,
                zone = zone,
            ),
        )
    }

    @Test
    fun `no window configured means no quiet skip`() {
        assertNull(
            automationSkipReason(
                nowMs = hourMs(3),
                pausedUntilMs = 0L,
                quietStartHour = null,
                quietEndHour = null,
                zone = zone,
            ),
        )
        // start == end is an empty window, not a 24h one.
        assertNull(
            automationSkipReason(
                nowMs = hourMs(3),
                pausedUntilMs = 0L,
                quietStartHour = 5,
                quietEndHour = 5,
                zone = zone,
            ),
        )
    }

    @Test
    fun `a non-wrapping quiet window is respected`() {
        assertEquals(
            AutomationSkip.QUIET,
            automationSkipReason(
                nowMs = hourMs(10),
                pausedUntilMs = 0L,
                quietStartHour = 9,
                quietEndHour = 11,
                zone = zone,
            ),
        )
        assertNull(
            automationSkipReason(
                nowMs = hourMs(12),
                pausedUntilMs = 0L,
                quietStartHour = 9,
                quietEndHour = 11,
                zone = zone,
            ),
        )
    }
}

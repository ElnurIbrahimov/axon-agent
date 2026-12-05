package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class CatchupPlannerTest {

    private fun job(catchup: String, cron: String = "0 * * * *") = ScheduledJobEntity(
        id = "j", name = "n", prompt = "p", assistantId = "a",
        scheduleType = "cron", cronExpression = cron, timezone = "UTC",
        catchup = catchup, createdAtMs = 0L,
    )

    private fun onceJob(atUnixMs: Long, lastRunAtMs: Long? = null) = ScheduledJobEntity(
        id = "j", name = "n", prompt = "p", assistantId = "a",
        scheduleType = "once", atUnixMs = atUnixMs, createdAtMs = 0L,
        lastRunAtMs = lastRunAtMs,
    )

    private val z = ZoneId.of("UTC")
    private fun ms(d: Int, h: Int) = LocalDateTime.of(2026, 6, d, h, 0).atZone(z).toInstant().toEpochMilli()

    @Test
    fun `skip policy with 5 missed produces zero fires plus 5 skipped rows`() {
        val plan = CatchupPlanner.plan(
            job = job("skip"),
            lastRunMs = ms(1, 8),     // last fire June 1 08:00
            nowMs = ms(1, 13)         // now June 1 13:00 → 5 missed: 9,10,11,12,13
        )
        assertEquals(0, plan.fireDelaysMs.size)
        assertEquals(5, plan.skippedCatchupCount)
        // Ten-lens 2026-10-13 (L10 10-BG-02) - slotless policies keep the legacy stamp path.
        assertEquals(0, plan.fireSlotsMs.size)
    }

    @Test
    fun `fire_once empty missed produces zero fires`() {
        val plan = CatchupPlanner.plan(
            job = job("fire_once"),
            lastRunMs = ms(1, 12),
            nowMs = ms(1, 12),        // no time elapsed
        )
        assertEquals(0, plan.fireDelaysMs.size)
        assertEquals(0, plan.skippedCatchupCount)
    }

    @Test
    fun `fire_once 5 missed produces 1 fire and 4 skipped rows`() {
        val plan = CatchupPlanner.plan(
            job = job("fire_once"),
            lastRunMs = ms(1, 8),
            nowMs = ms(1, 13),
        )
        assertEquals(listOf(0L), plan.fireDelaysMs)
        assertEquals(4, plan.skippedCatchupCount)
    }

    @Test
    fun `fire_all 3 missed produces 3 staggered fires with per-window slots`() {
        val plan = CatchupPlanner.plan(
            job = job("fire_all"),
            lastRunMs = ms(1, 8),
            nowMs = ms(1, 11),        // 3 missed: 9, 10, 11
        )
        assertEquals(listOf(0L, 2_000L, 4_000L), plan.fireDelaysMs)
        assertEquals(0, plan.skippedCatchupCount)
        // Ten-lens 2026-10-13 (L10 10-BG-02) - each fire carries its OWN missed-window
        // timestamp; a shared stamp made fires #2..N collide with the replay guard.
        assertEquals(listOf(ms(1, 9), ms(1, 10), ms(1, 11)), plan.fireSlotsMs)
    }

    @Test
    fun `fire_all 25 missed produces 20 fires plus 5 skipped and keeps the most recent windows`() {
        val plan = CatchupPlanner.plan(
            job = job("fire_all"),
            lastRunMs = ms(1, 0),
            nowMs = ms(2, 1),         // 25 missed: hours 1..25
        )
        assertEquals(20, plan.fireDelaysMs.size)
        assertEquals(5, plan.skippedCatchupCount)
        assertEquals(20, plan.fireSlotsMs.size)
        assertEquals(ms(1, 6), plan.fireSlotsMs.first())
        assertEquals(ms(2, 1), plan.fireSlotsMs.last())
        assertEquals(20, plan.fireSlotsMs.toSet().size)
    }

    @Test
    fun `skip policy caps skippedCatchupCount when a device was off for a very long time`() {
        // A device off for ~200 days with an hourly job would otherwise queue ~4800
        // sequential Room inserts (one per missed window) in CronBootReceiver. Must be
        // bounded regardless of how long the device was off.
        val hourMs = 60L * 60 * 1000L
        val plan = CatchupPlanner.plan(
            job = job("skip"),
            lastRunMs = 0L,
            nowMs = 5_000L * hourMs, // 5000 missed hourly ticks
        )
        assertEquals(0, plan.fireDelaysMs.size)
        assertEquals(100, plan.skippedCatchupCount)
    }

    @Test
    fun `fire_once caps its trailing skipped count for a very long outage`() {
        val hourMs = 60L * 60 * 1000L
        val plan = CatchupPlanner.plan(
            job = job("fire_once"),
            lastRunMs = 0L,
            nowMs = 5_000L * hourMs,
        )
        assertEquals(listOf(0L), plan.fireDelaysMs)
        assertEquals(100, plan.skippedCatchupCount)
    }

    @Test
    fun `once-mode missed past fire produces plan with delay-0 and no skipped rows`() {
        val atMs = ms(1, 8)           // scheduled for June 1 08:00
        val nowMs = ms(1, 10)         // now June 1 10:00 — already past
        val plan = CatchupPlanner.plan(
            job = onceJob(atUnixMs = atMs, lastRunAtMs = null),
            lastRunMs = null,
            nowMs = nowMs,
        )
        assertEquals(listOf(0L), plan.fireDelaysMs)
        assertEquals(0, plan.skippedCatchupCount)
    }

    @Test
    fun `once-mode already-fired returns empty plan`() {
        val atMs = ms(1, 8)
        val firedMs = ms(1, 8)        // was fired at its scheduled time
        val nowMs = ms(1, 10)
        val plan = CatchupPlanner.plan(
            job = onceJob(atUnixMs = atMs, lastRunAtMs = firedMs),
            lastRunMs = firedMs,
            nowMs = nowMs,
        )
        assertEquals(0, plan.fireDelaysMs.size)
        assertEquals(0, plan.skippedCatchupCount)
    }
    // ---- improve-10 M42 - schedule robustness ----

    @Test
    fun `stale once fire is recorded missed instead of firing late`() {
        val at = ms(1, 8) // June 1 08:00
        val events = listOf(
            (ms(1, 9) to true),   // 1h late - still fires
            (ms(2, 8) to true),   // exactly 24h - boundary stays on the fire side
            (ms(3, 8) to false),  // 48h late - recorded missed
        )
        for ((now, shouldFire) in events) {
            val plan = CatchupPlanner.plan(
                job = onceJob(atUnixMs = at, lastRunAtMs = null),
                lastRunMs = null,
                nowMs = now,
            )
            if (shouldFire) {
                assertEquals(listOf(0L), plan.fireDelaysMs)
                assertEquals(0, plan.skippedCatchupCount)
            } else {
                assertEquals(emptyList<Long>(), plan.fireDelaysMs)
                assertEquals(1, plan.skippedCatchupCount)
            }
        }
    }

    // ---- startAtUnixMs / endAtUnixMs and skipped windows ----

    @Test
    fun `a job that starts later catches up nothing before its start`() {
        // Created June 1 00:00 to start June 1 11:00; the phone was off until 13:00.
        val startsLater = job("fire_all").copy(createdAtMs = ms(1, 0), startAtUnixMs = ms(1, 11))
        val plan = CatchupPlanner.plan(startsLater, lastRunMs = null, nowMs = ms(1, 13))
        assertEquals(listOf(ms(1, 11), ms(1, 12), ms(1, 13)), plan.fireSlotsMs)
        assertEquals(0, plan.skippedCatchupCount)

        // A start still ahead: nothing at all, not even skipped rows.
        val notYet = job("skip").copy(createdAtMs = ms(1, 0), startAtUnixMs = ms(2, 0))
        val none = CatchupPlanner.plan(notYet, lastRunMs = null, nowMs = ms(1, 13))
        assertEquals(0, none.fireDelaysMs.size)
        assertEquals(0, none.skippedCatchupCount)
    }

    @Test
    fun `windows after its end are not replayed`() {
        val ended = job("fire_all").copy(endAtUnixMs = ms(1, 10))
        val plan = CatchupPlanner.plan(ended, lastRunMs = ms(1, 8), nowMs = ms(1, 13))
        assertEquals(listOf(ms(1, 9), ms(1, 10)), plan.fireSlotsMs)
        assertEquals(0, plan.skippedCatchupCount)

        val skipped = CatchupPlanner.plan(job("skip").copy(endAtUnixMs = ms(1, 10)), lastRunMs = ms(1, 8), nowMs = ms(1, 13))
        assertEquals(2, skipped.skippedCatchupCount)
    }

    @Test
    fun `a window skipped for quiet hours or a pause is not caught up after a reboot`() {
        // The last real run was 08:00; 09:00 and 10:00 were skipped for quiet hours, which writes
        // a run row with the slot but leaves lastRunAtMs alone. The phone was then off until 13:00.
        val plan = CatchupPlanner.plan(
            job = job("fire_all"),
            lastRunMs = ms(1, 8),
            nowMs = ms(1, 13),
            lastSkippedSlotMs = ms(1, 10),
        )
        assertEquals(listOf(ms(1, 11), ms(1, 12), ms(1, 13)), plan.fireSlotsMs)
        // A skip older than the last run changes nothing.
        val older = CatchupPlanner.plan(job("fire_all"), lastRunMs = ms(1, 8), nowMs = ms(1, 11), lastSkippedSlotMs = ms(1, 7))
        assertEquals(listOf(ms(1, 9), ms(1, 10), ms(1, 11)), older.fireSlotsMs)
    }

    @Test
    fun `boot receiver re-arms on clock changes without catchup`() {
        val receiver = java.io.File(
            "src/main/java/me/rerere/rikkahub/service/CronBootReceiver.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(receiver.contains("Intent.ACTION_TIMEZONE_CHANGED"))
        assertTrue(receiver.contains("android.intent.action.TIME_SET"))
        assertTrue(receiver.contains("isClockChange"))
        assertTrue(receiver.contains("scheduler.rearmAllEnabled()"))
        val manifest = java.io.File("src/main/AndroidManifest.xml").readText().replace("\r\n", "\n")
        assertTrue(manifest.contains("android.intent.action.TIMEZONE_CHANGED"))
        assertTrue(manifest.contains("android.intent.action.TIME_SET"))
    }
}

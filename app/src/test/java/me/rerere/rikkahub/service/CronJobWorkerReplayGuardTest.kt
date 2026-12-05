package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the replay-guard bug where a manual fire (trigger_job_now) stamped the FUTURE
 * scheduled slot into its run row, causing the next regular fire at that slot to be
 * suppressed as `process_killed_replay`.
 *
 * Live reproduction on `beta` 2026-05-16:
 *   - Job "Daily Weather Brief" created May 15 3:27:06 PM Riyadh (cron `0 8 * * *`).
 *     `nextRunAtMs` was correctly set to May 16 8:00:00 AM.
 *   - The LLM immediately auto-fired `trigger_job_now` (30s later) as a test run.
 *     The manual fire stamped `scheduledAtMs = May 16 8:00 AM` and succeeded.
 *   - May 16 8:00 AM the real cron fired. Replay guard saw the manual row with the
 *     same `scheduledAtMs` and suppressed today's run as `process_killed_replay`.
 *   - User did not get their weather brief.
 *
 * The fix is twofold and both halves are tested here:
 *   1. [computeRunSlot]: manual fires stamp nowMs, not job.nextRunAtMs.
 *   2. [shouldSuppressAsReplay]: a matching slot with a terminal non-skip row suppresses a
 *      natural fire regardless of age (10-BG-06); catchup fires keep the bounded window.
 *      Nothing here can suppress a MANUAL fire - the call site skips the guard for those.
 */
class CronJobWorkerReplayGuardTest {

    private fun row(
        scheduledAtMs: Long,
        startedAtMs: Long,
        outcome: String = "success",
    ) = ScheduledJobRunEntity(
        id = "row-${startedAtMs}",
        jobId = "job-1",
        mode = "llm",
        scheduledAtMs = scheduledAtMs,
        startedAtMs = startedAtMs,
        finishedAtMs = startedAtMs + 1_000L,
        outcome = outcome,
        conversationId = null,
        errorMessage = null,
    )

    // ---------- computeRunSlot ----------

    @Test
    fun `manual fire stamps nowMs even when nextRunAtMs points to a future slot`() {
        val now = 1_000L
        val futureSlot = 1_000_000L
        assertEquals(
            "manual fires aren't bound to a scheduled slot — they happened at nowMs",
            now,
            computeRunSlot(isManual = true, jobNextRunAtMs = futureSlot, nowMs = now),
        )
    }

    @Test
    fun `natural fire stamps the planned slot so a WorkManager replay can be detected`() {
        val now = 999_999L
        val slot = 1_000_000L
        assertEquals(slot, computeRunSlot(isManual = false, jobNextRunAtMs = slot, nowMs = now))
    }

    @Test
    fun `natural fire with null nextRunAtMs falls back to nowMs`() {
        val now = 42L
        assertEquals(now, computeRunSlot(isManual = false, jobNextRunAtMs = null, nowMs = now))
    }

    // ---------- shouldSuppressAsReplay ----------

    @Test
    fun `no prior row never suppresses`() {
        assertFalse(shouldSuppressAsReplay(priorRow = null, slotMs = 100L, nowMs = 200L))
    }

    @Test
    fun `different scheduledAtMs never suppresses (subsequent natural tick)`() {
        val prior = row(scheduledAtMs = 100L, startedAtMs = 100L)
        assertFalse(shouldSuppressAsReplay(prior, slotMs = 200L, nowMs = 200L))
    }

    @Test
    fun `matching scheduledAtMs and recent startedAtMs suppresses (genuine replay)`() {
        // A worker crashed mid-execute; WorkManager replays it ~30s later.
        val prior = row(scheduledAtMs = 1_000L, startedAtMs = 1_000L)
        assertTrue(shouldSuppressAsReplay(prior, slotMs = 1_000L, nowMs = 1_000L + 30_000L))
    }

    @Test
    fun `matching scheduledAtMs at the window edge still suppresses`() {
        val prior = row(scheduledAtMs = 1_000L, startedAtMs = 1_000L)
        // nowMs is exactly REPLAY_WINDOW_MS after the prior startedAtMs — still in window.
        assertTrue(shouldSuppressAsReplay(prior, slotMs = 1_000L, nowMs = 1_000L + REPLAY_WINDOW_MS))
    }

    @Test
    fun `stale terminal row for the same slot suppresses a natural fire — 10-BG-06`() {
        // A run killed mid-execute, replayed by WorkManager only after the phone idles for
        // hours: the slot already has a terminal non-skip result, so the deferred replay
        // must be suppressed instead of executing the slot a second time.
        val slot = 1_778_907_600_000L
        val prior = row(scheduledAtMs = slot, startedAtMs = slot + 1_000L, outcome = "process_killed_replay")
        val hoursLater = prior.startedAtMs + 3L * 60 * 60 * 1_000L
        assertTrue(shouldSuppressAsReplay(prior, slotMs = slot, nowMs = hoursLater))
    }

    @Test
    fun `catchup fires keep the bounded window`() {
        val slot = 1_778_907_600_000L
        val prior = row(scheduledAtMs = slot, startedAtMs = slot, outcome = "success")
        val hoursLater = prior.startedAtMs + 3L * 60 * 60 * 1_000L
        assertFalse(shouldSuppressAsReplay(prior, slotMs = slot, nowMs = hoursLater, isCatchup = true))
        assertTrue(shouldSuppressAsReplay(prior, slotMs = slot, nowMs = hoursLater, isCatchup = false))
    }

    @Test
    fun `concurrent_skip prior row never suppresses`() {
        val prior = row(scheduledAtMs = 1_000L, startedAtMs = 1_000L, outcome = "concurrent_skip")
        assertFalse(shouldSuppressAsReplay(prior, slotMs = 1_000L, nowMs = 1_001L))
    }

    @Test
    fun `skipped_catchup prior row never suppresses`() {
        val prior = row(scheduledAtMs = 1_000L, startedAtMs = 1_000L, outcome = "skipped_catchup")
        assertFalse(shouldSuppressAsReplay(prior, slotMs = 1_000L, nowMs = 1_001L))
    }

    // ---------- composition: the actual bug end-to-end (pure-function form) ----------

    @Test
    fun `manual fire at creation does not poison the next natural fire`() {
        // Replays the live Daily Weather Brief sequence using only the pure helpers.
        val createdAtMs = 1_778_848_026_977L                  // May 15 3:27:06 PM Riyadh
        val plannedSlot = 1_778_907_600_000L                  // May 16 8:00:00 AM Riyadh

        // 1. LLM calls trigger_job_now 30s after creation. Manual fire stamps nowMs.
        val manualNow = createdAtMs + 30_000L
        val manualSlot = computeRunSlot(isManual = true, jobNextRunAtMs = plannedSlot, nowMs = manualNow)
        assertEquals("manual fire must NOT stamp the future slot", manualNow, manualSlot)
        val manualRow = row(scheduledAtMs = manualSlot, startedAtMs = manualNow)

        // 2. May 16 8:00 AM — natural fire. Stamps the planned slot. Guard sees the
        //    manual row but its scheduledAtMs is different (manualNow != plannedSlot)
        //    AND it's 16h old. Both halves of the fix must hold; either alone suffices.
        val naturalNow = plannedSlot
        val naturalSlot = computeRunSlot(isManual = false, jobNextRunAtMs = plannedSlot, nowMs = naturalNow)
        assertEquals(plannedSlot, naturalSlot)
        assertFalse(
            "natural fire must not be suppressed by a stale manual row",
            shouldSuppressAsReplay(manualRow, slotMs = naturalSlot, nowMs = naturalNow),
        )
    }

    @Test
    fun `the suppressed-replay path re-arms the schedule`() {
        // Full-protocol round - the tail that advances the schedule never ran for a killed
        // attempt, so without a re-arm the job stayed enabled=true with a past slot and no
        // pending work request: silently never firing again until reboot/edit. The
        // suppression branch must re-schedule before it returns.
        val src = java.io.File(
            "src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt"
        ).readText().replace("\r\n", "\n")
        val suppress = src.indexOf("suppressing likely WorkManager replay")
        assertTrue("suppression branch missing", suppress > 0)
        // deep-10 04-F1 refactor: the re-arm goes through the shared reArmPastSlot helper
        // (also used by the quiet-skip + concurrent-skip branches).
        val rearm = src.indexOf("reArmPastSlot(job", suppress)
        val ret = src.indexOf("return Result.success()", suppress)
        assertTrue("re-arm missing in the suppression branch", rearm > suppress)
        assertTrue("re-arm must precede the early return", ret == -1 || rearm < ret)
        assertTrue("the helper must schedule through the scheduler", src.contains("scheduler.schedule(advanced)"))
    }

    @Test
    fun `a skipped_quiet row does not suppress a replay`() {
        // Quiet-guard round - skips are re-evaluable: a replay re-runs the guards and
        // re-skips inside the window rather than being suppressed as a duplicate.
        val quiet = row(scheduledAtMs = 5_000L, startedAtMs = 5_000L, outcome = "skipped_quiet")
        assertFalse(shouldSuppressAsReplay(quiet, slotMs = 5_000L, nowMs = 5_100L))
        assertFalse(shouldSuppressAsReplay(quiet.copy(outcome = "skipped_paused"), slotMs = 5_000L, nowMs = 5_100L))

        // Control: an ordinary recent row still suppresses.
        assertTrue(shouldSuppressAsReplay(quiet.copy(outcome = "success"), slotMs = 5_000L, nowMs = 5_100L))
    }

    @Test
    fun `a cancelled fire does not suppress the slot firing again`() {
        // A fire cancelled mid-run (a boot or clock re-arm, the alarm, a system stop) never
        // delivered: treating its row as a finished replay consumed the slot for nothing.
        val cancelled = row(scheduledAtMs = 5_000L, startedAtMs = 5_000L, outcome = "cancelled")
        assertFalse(shouldSuppressAsReplay(cancelled, slotMs = 5_000L, nowMs = 5_100L))
        assertFalse(shouldSuppressAsReplay(cancelled, slotMs = 5_000L, nowMs = 5_100L, isCatchup = true))
        assertTrue(shouldSuppressAsReplay(cancelled.copy(outcome = "failed"), slotMs = 5_000L, nowMs = 5_100L))
    }

    @Test
    fun `an unfinished row from a previous process re-fires instead of being suppressed`() {
        // 2026-10-22 ten-lens L06-2 - a fire killed mid-generation leaves the optimistic row
        // (outcome='success', finishedAtMs=null). Suppressing it wrote process_killed_replay,
        // consumed the slot and disabled a once job - the delivery was silently lost.
        val orphan = row(scheduledAtMs = 1_000L, startedAtMs = 1_000L).copy(finishedAtMs = null)
        assertFalse(
            shouldSuppressAsReplay(
                orphan,
                slotMs = 1_000L,
                nowMs = 1_000L + 30_000L,
                processStartMs = 2_000_000L,
            ),
        )
    }

    @Test
    fun `an unfinished row that started in this process is still in flight`() {
        val inFlight = row(scheduledAtMs = 1_000L, startedAtMs = 1_000L).copy(finishedAtMs = null)
        assertTrue(
            shouldSuppressAsReplay(
                inFlight,
                slotMs = 1_000L,
                nowMs = 1_000L + 30_000L,
                processStartMs = 500L,
            ),
        )
    }

    @Test
    fun `a finished row suppresses regardless of process age`() {
        val done = row(scheduledAtMs = 1_000L, startedAtMs = 1_000L)
        assertTrue(
            shouldSuppressAsReplay(
                done,
                slotMs = 1_000L,
                nowMs = 9_000_000L,
                processStartMs = 2_000_000L,
            ),
        )
    }

    @Test
    fun `catchup fires stamp the enqueue-time slot, not the rewritten future one`() {
        // deep-10 04-F5 - a boot catchup fire used job.nextRunAtMs AFTER the boot rewrite,
        // stamping a future regular slot; the real fire for that slot then looked like a
        // WorkManager replay and was suppressed. Catchup fires now carry the captured slot.
        val slot = 1_000_000L
        assertEquals(slot, resolveScheduledAtMs(
            isManual = false, isCatchup = true, catchupSlotMs = slot,
            jobNextRunAtMs = slot + 5_000_000L, nowMs = 2_000_000L,
        ))
        assertEquals(2_000_000L, resolveScheduledAtMs(
            isManual = false, isCatchup = true, catchupSlotMs = 0L,
            jobNextRunAtMs = null, nowMs = 2_000_000L,
        ))
        assertEquals(slot + 1L, resolveScheduledAtMs(
            isManual = false, isCatchup = false, catchupSlotMs = 0L,
            jobNextRunAtMs = slot + 1L, nowMs = slot,
        ))
    }
}

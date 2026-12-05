package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.data.telegram.TelegramPollStallTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 24 — JVM unit tests for [TelegramPollStallChecker].
 *
 * The pure [TelegramPollStallChecker.decide] function carries the load-bearing logic
 * (healthy / restart / escalate), so it is tested directly. A short integration test then
 * drives the [TelegramPollStallChecker.monitor] loop with a tiny interval to confirm a
 * stall actually triggers the restart callback.
 */
class TelegramPollStallCheckerTest {

    private fun checker(
        tracker: TelegramPollStallTracker,
        onRestart: () -> Unit = {},
        onEscalate: () -> Unit = {},
        intervalMs: Long = TelegramPollStallChecker.CHECK_INTERVAL_MS,
        thresholdMs: Long = TelegramPollStallTracker.DEFAULT_STALL_THRESHOLD_MS,
    ) = TelegramPollStallChecker(tracker, onRestart, onEscalate, intervalMs, thresholdMs)

    @Test
    fun `decide returns NONE when not stalled`() {
        val c = checker(TelegramPollStallTracker())
        assertEquals(TelegramPollStallChecker.Action.NONE, c.decide(stalled = false, restartCountInWindow = 0))
        assertEquals(
            "even a high restart count is irrelevant when healthy",
            TelegramPollStallChecker.Action.NONE,
            c.decide(stalled = false, restartCountInWindow = 99),
        )
    }

    @Test
    fun `decide restarts the poll loop when stalled under the flap ceiling`() {
        val c = checker(TelegramPollStallTracker())
        assertEquals(
            TelegramPollStallChecker.Action.RESTART_POLL_LOOP,
            c.decide(stalled = true, restartCountInWindow = 0),
        )
        assertEquals(
            TelegramPollStallChecker.Action.RESTART_POLL_LOOP,
            c.decide(stalled = true, restartCountInWindow = TelegramPollStallTracker.FLAP_RESTART_CEILING - 1),
        )
    }

    @Test
    fun `decide escalates when stalled and at or over the flap ceiling`() {
        val c = checker(TelegramPollStallTracker())
        assertEquals(
            TelegramPollStallChecker.Action.ESCALATE,
            c.decide(stalled = true, restartCountInWindow = TelegramPollStallTracker.FLAP_RESTART_CEILING),
        )
        assertEquals(
            TelegramPollStallChecker.Action.ESCALATE,
            c.decide(stalled = true, restartCountInWindow = TelegramPollStallTracker.FLAP_RESTART_CEILING + 10),
        )
    }

    @Test
    fun `monitor restarts the poll loop on a real stall`() = runBlocking {
        // Tracker is never markUpdate()'d after construction, so with a near-zero threshold
        // it reads as stalled on the very first tick.
        val tracker = TelegramPollStallTracker()
        var restarts = 0
        val c = checker(
            tracker = tracker,
            onRestart = { restarts++ },
            intervalMs = 20L,
            thresholdMs = 1L,
        )
        // Let a couple of ticks run, then bail — monitor() loops forever by design.
        withTimeoutOrNull(200L) { c.monitor() }
        assertTrue("a stalled tracker should have triggered at least one poll-loop restart", restarts >= 1)
        assertTrue("tracker.restartCount should track the restarts", tracker.restartCount >= 1)
    }

    @Test
    fun `offline, the poll loop is left alone, and back online it restarts once`() = runBlocking {
        // With no network getUpdates is silent because nothing can reach Telegram, not because
        // the loop is stuck. Every tick restarted it anyway, the restarts hit the flap ceiling,
        // and about twelve minutes offline escalated to a service restart that ended the bot.
        val tracker = TelegramPollStallTracker()
        var online = false
        var restarts = 0
        var escalations = 0
        val c = TelegramPollStallChecker(
            tracker = tracker,
            restartPollLoop = { restarts++ },
            onEscalate = { escalations++ },
            checkIntervalMs = 10L,
            stallThresholdMs = 50L,
            isNetworkUsable = { online },
        )
        delay(100) // the last update is already older than the threshold: a real stall
        val job = launch { c.monitor() }
        delay(300)
        assertEquals("no restarts while offline", 0, restarts)
        assertEquals("no escalation while offline", 0, escalations)

        online = true
        delay(100)
        job.cancel()
        assertTrue("back online, the loop reconnects", restarts >= 1)
        assertEquals(0, escalations)
    }

    @Test
    fun `escalation cooldown is 5 minutes the first time and 15 minutes after`() {
        assertEquals(5L * 60_000L, TelegramPollStallChecker.escalationCooldownMs(1))
        assertEquals(15L * 60_000L, TelegramPollStallChecker.escalationCooldownMs(2))
        assertEquals(15L * 60_000L, TelegramPollStallChecker.escalationCooldownMs(9))
    }

    @Test
    fun `after an escalation the checker backs off for the cooldown instead of recycling again`() = runBlocking {
        val tracker = TelegramPollStallTracker()
        var restarts = 0
        var escalations = 0
        val c = TelegramPollStallChecker(
            tracker = tracker,
            restartPollLoop = { restarts++ },
            onEscalate = { escalations++ },
            checkIntervalMs = 5L,
            stallThresholdMs = 1L,
            cooldownMs = { 60_000L },
        )
        withTimeoutOrNull(400L) { c.monitor() }
        assertEquals("one escalation, then the cooldown holds", 1, escalations)
        assertEquals(TelegramPollStallTracker.FLAP_RESTART_CEILING, restarts)
        assertEquals(1, c.escalations)
    }

    @Test
    fun `a loop that never answers is never given up on, and one answer ends the outage`() = runBlocking {
        // The tracker never sees getUpdates answer: the old escalation stopped the service here
        // and left the bot dead for up to an hour. Now the checker keeps recycling the loop
        // after each cooldown, and the first real answer clears the notice once.
        val tracker = TelegramPollStallTracker()
        var restarts = 0
        var escalations = 0
        var recovered = 0
        val c = TelegramPollStallChecker(
            tracker = tracker,
            restartPollLoop = { restarts++ },
            onEscalate = { escalations++ },
            checkIntervalMs = 2L,
            stallThresholdMs = 1L,
            onRecovered = { recovered++ },
            cooldownMs = { 20L },
        )
        val job = launch { c.monitor() }
        delay(500)
        assertTrue("it escalates again after the cooldown: $escalations", escalations >= 2)
        assertTrue("it keeps recycling after an escalation: $restarts", restarts > TelegramPollStallTracker.FLAP_RESTART_CEILING)
        assertEquals("no recovery while nothing answers", 0, recovered)

        tracker.markUpdate()
        delay(60)
        job.cancel()
        assertEquals("one answer ends the outage once", 1, recovered)
    }

    @Test
    fun `monitor does nothing while the tracker stays fresh`() = runBlocking {
        val tracker = TelegramPollStallTracker()
        var restarts = 0
        var escalations = 0
        val c = checker(
            tracker = tracker,
            onRestart = { restarts++ },
            onEscalate = { escalations++ },
            intervalMs = 20L,
            thresholdMs = 10_000L,  // generous — the tracker is freshly stamped, never stalls
        )
        withTimeoutOrNull(150L) { c.monitor() }
        assertEquals(0, restarts)
        assertEquals(0, escalations)
    }
}

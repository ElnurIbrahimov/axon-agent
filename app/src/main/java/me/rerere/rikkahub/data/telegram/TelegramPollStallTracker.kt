package me.rerere.rikkahub.data.telegram

import java.util.concurrent.atomic.AtomicLong

/**
 * Phase 24 — per-update timestamp + restart counter for Telegram long-poll stall detection.
 *
 * `TelegramBotHealthWorker` only knows whether the foreground service is alive — it can't
 * see a `getUpdates` loop that's gone silent INSIDE a live FGS (stuck socket, OEM network
 * freeze, DNS wedge after a background transition). This tracker closes that gap: the poll
 * loop calls [markUpdate] on every `getUpdates` Telegram answers (updates, an empty result,
 * or a 409 Conflict while something else holds the bot's update stream), and a companion
 * checker periodically asks [isStalled].
 *
 * One instance per [me.rerere.rikkahub.service.TelegramBotService] lifecycle. Thread-safe:
 * the poll loop and the checker run on different coroutines.
 */
class TelegramPollStallTracker {

    // A clock that stops while the CPU sleeps: with no wake lock held during the long poll,
    // a wall clock counted suspended time as a stall and restarted a healthy loop.
    private fun now(): Long = System.nanoTime() / 1_000_000L

    private val lastUpdateAtMs = AtomicLong(now())

    /**
     * Number of times the stall checker has recycled the poll loop. Telemetry only — read
     * by the checker's flapping-defence logic and the Doctor `service.telegram_poll_stall`
     * row.
     */
    @Volatile
    var restartCount: Int = 0
        private set

    private val successes = AtomicLong(0L)

    /** `getUpdates` round trips Telegram answered; [resetBaseline] calls do not count. */
    val successCount: Long get() = successes.get()

    /**
     * Called on every `getUpdates` round trip Telegram answers: updates, an empty result, or a
     * 409 Conflict (Telegram is reachable; another poller or a webhook has the stream).
     */
    fun markUpdate() {
        lastUpdateAtMs.set(now())
        successes.incrementAndGet()
    }

    /**
     * Restart the silence clock without counting an answer: the checker calls this after it
     * recycles the loop, so the fresh loop gets a whole threshold, and an outage it is waiting
     * out does not read as over. The poll loop calls it after waiting out a 409 back-off, so
     * the wait and the next long poll are not added up into a false stall.
     */
    fun resetBaseline() {
        lastUpdateAtMs.set(now())
    }

    /** Milliseconds since the last successful `getUpdates`. */
    fun millisSinceLastUpdate(): Long = now() - lastUpdateAtMs.get()

    /**
     * True when the poll loop has been silent longer than [thresholdMs].
     *
     * Default 150 s = three missed 50-second long-poll cycles — unambiguous silence rather
     * than a slow network. `getUpdates` long-polls with `timeout=50`
     * ([TELEGRAM_LONG_POLL_SEC]) so the steady-state cadence is at most ~50 s.
     */
    fun isStalled(thresholdMs: Long = DEFAULT_STALL_THRESHOLD_MS): Boolean =
        millisSinceLastUpdate() > thresholdMs

    /** Incremented by the checker when it recycles the poll loop. */
    fun onPollLoopRestarted() {
        restartCount++
    }

    companion object {
        /** 150 seconds — see [isStalled] kdoc for the justification. */
        const val DEFAULT_STALL_THRESHOLD_MS = 3 * TELEGRAM_LONG_POLL_SEC * 1_000L

        /** Restart-count ceiling within [FLAP_WINDOW_MS] before the checker escalates (notice + backoff). */
        const val FLAP_RESTART_CEILING = 5

        /** Window over which [FLAP_RESTART_CEILING] restarts counts as flapping. */
        const val FLAP_WINDOW_MS = 30L * 60_000L
    }
}

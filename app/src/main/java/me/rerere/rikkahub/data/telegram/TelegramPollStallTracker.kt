package me.rerere.rikkahub.data.telegram

import java.util.concurrent.atomic.AtomicLong

/**
 * Phase 24 — per-update timestamp + restart counter for Telegram long-poll stall detection.
 *
 * `TelegramBotHealthWorker` only knows whether the foreground service is alive — it can't
 * see a `getUpdates` loop that's gone silent INSIDE a live FGS (stuck socket, OEM network
 * freeze, DNS wedge after a background transition). This tracker closes that gap: the poll
 * loop calls [markUpdate] on every `getUpdates` Telegram answers (updates, an empty result),
 * or [markConflict] on a 409 Conflict while something else holds the bot's update stream, and a companion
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
     * When Telegram last answered, and when the bot last started: only answers and a start move
     * these, never [resetBaseline] (the stall checker's restart, a 409 back-off). The Doctor reads
     * them ([millisSinceLastAnswer]): the stall clock reset by every recycle read "answered 0 s ago"
     * all through an outage.
     */
    private val lastAnswerAtMs = AtomicLong(now())
    private val runStartedAtMs = AtomicLong(now())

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
     * 409 Conflicts in a row, up to the latest answer: more than 0 means another poller or a
     * webhook has the bot's updates right now. Read by the Doctor's Telegram row.
     */
    @Volatile
    var conflictsInARow: Int = 0
        private set

    /** Whether Telegram has answered since the service last started ([startRun]). */
    @Volatile
    var answeredSinceStart: Boolean = false
        private set

    /** Called on every `getUpdates` round trip Telegram answers with updates or an empty result. */
    fun markUpdate() {
        lastUpdateAtMs.set(now())
        lastAnswerAtMs.set(now())
        successes.incrementAndGet()
        conflictsInARow = 0
        answeredSinceStart = true
    }

    /**
     * A `getUpdates` answered 409 Conflict: Telegram is reachable (the stall checker must not read
     * the loop as dead), but another poller or a webhook has the stream.
     */
    fun markConflict() {
        lastUpdateAtMs.set(now())
        lastAnswerAtMs.set(now())
        successes.incrementAndGet()
        conflictsInARow++
        answeredSinceStart = true
    }

    /**
     * The service started (or restarted) the bot: a fresh silence clock, nothing answered yet.
     * Not an answer, so [successCount] does not move.
     */
    fun startRun() {
        lastUpdateAtMs.set(now())
        runStartedAtMs.set(now())
        conflictsInARow = 0
        answeredSinceStart = false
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

    /** Milliseconds since the last successful `getUpdates`, or since the last [resetBaseline]. */
    fun millisSinceLastUpdate(): Long = now() - lastUpdateAtMs.get()

    /**
     * Milliseconds since Telegram last answered in this run of the bot (since its start, when it has
     * not answered yet). Not moved by [resetBaseline].
     */
    fun millisSinceLastAnswer(): Long = now() - maxOf(lastAnswerAtMs.get(), runStartedAtMs.get())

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

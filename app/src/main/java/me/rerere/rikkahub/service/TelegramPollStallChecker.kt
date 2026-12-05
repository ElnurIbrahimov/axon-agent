package me.rerere.rikkahub.service

import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import me.rerere.rikkahub.data.telegram.TelegramPollStallTracker
import kotlin.coroutines.coroutineContext

private const val TAG = "TelegramPollStall"

/**
 * Phase 24 — periodic stall checker for the Telegram long-poll loop.
 *
 * Launched as a child coroutine of [TelegramBotService]'s scope (so it is auto-cancelled
 * on FGS teardown). Every [CHECK_INTERVAL_MS] it asks the [TelegramPollStallTracker]
 * whether `getUpdates` has gone silent. On a stall it recycles the POLL LOOP — not the
 * service: the FGS stays alive and only the long-poll coroutine is torn down and
 * relaunched, which avoids the FGS-restart cost (notification flash, OkHttp re-warm) when
 * the stall is just a stuck connection.
 *
 * Flapping defence: if the loop has been recycled more than
 * [TelegramPollStallTracker.FLAP_RESTART_CEILING] times within
 * [TelegramPollStallTracker.FLAP_WINDOW_MS], Telegram is probably unreachable on a network
 * that still validates (an outage, captive DNS, a VPN hiccup). The checker then escalates
 * through [onEscalate] (the service recycles the loop once more and tells him, once, that the
 * bot can't reach Telegram and keeps trying) and backs off for [escalationCooldownMs]: 5
 * minutes after the first escalation, 15 after each later one. The service is never stopped:
 * the poll loop keeps its own retries throughout, and the first `getUpdates` that answers
 * ends the outage through [onRecovered], which clears the notice.
 *
 * The decision logic is factored into [decide] so it can be unit-tested without a live
 * coroutine or a real service.
 */
class TelegramPollStallChecker(
    private val tracker: TelegramPollStallTracker,
    /** Tears down the current poll coroutine and starts a fresh one. */
    private val restartPollLoop: () -> Unit,
    /** Escalation hook — the loop keeps stalling: recycle it and tell him (once per outage). */
    private val onEscalate: () -> Unit,
    private val checkIntervalMs: Long = CHECK_INTERVAL_MS,
    private val stallThresholdMs: Long = TelegramPollStallTracker.DEFAULT_STALL_THRESHOLD_MS,
    /** True when a validated internet connection is up (see [telegramNetworkUsable]). */
    private val isNetworkUsable: () -> Boolean = { true },
    /** `getUpdates` answered again after an escalation: the outage is over. */
    private val onRecovered: () -> Unit = {},
    /** Backoff after the n-th escalation of an outage; injectable for tests. */
    private val cooldownMs: (Int) -> Long = { escalationCooldownMs(it) },
) {

    /** Escalations in the current outage; back to 0 when `getUpdates` answers again. */
    @Volatile
    var escalations: Int = 0
        private set

    /** Wall-clock time before which the checker neither recycles nor escalates again. */
    @Volatile
    var cooldownUntilMs: Long = 0L
        private set

    private var successesAtEscalation = 0L

    /** What the checker should do on a given tick. */
    enum class Action {
        /** Poll loop is healthy — nothing to do. */
        NONE,

        /** Stalled, restart count under the flap ceiling — recycle the poll loop. */
        RESTART_POLL_LOOP,

        /** Stalled AND flapping — escalate: recycle, tell him once, back off. */
        ESCALATE,
    }

    /**
     * Pure decision: given whether the loop is stalled and how many times it has already
     * been restarted within the flap window, decide what to do. No side effects.
     */
    fun decide(stalled: Boolean, restartCountInWindow: Int): Action = when {
        !stalled -> Action.NONE
        restartCountInWindow >= TelegramPollStallTracker.FLAP_RESTART_CEILING -> Action.ESCALATE
        else -> Action.RESTART_POLL_LOOP
    }

    /**
     * The monitor loop. Runs until its coroutine is cancelled (FGS teardown). Tracks the
     * restart count inside a sliding [TelegramPollStallTracker.FLAP_WINDOW_MS] window so a
     * slow trickle of restarts over hours doesn't falsely trip the flap escalation.
     */
    suspend fun monitor() {
        logSafe { Log.i(TAG, "monitor: starting (interval=${checkIntervalMs}ms threshold=${stallThresholdMs}ms)") }
        var windowStartMs = System.currentTimeMillis()
        var restartsInWindow = 0
        var wasOffline = false
        while (coroutineContext.isActive) {
            delay(checkIntervalMs)
            val nowMs = System.currentTimeMillis()
            if (escalations > 0 && tracker.successCount > successesAtEscalation) {
                // getUpdates answered since the last escalation: Telegram is reachable again.
                logSafe { Log.i(TAG, "monitor: getUpdates answers again after $escalations escalation(s)") }
                escalations = 0
                cooldownUntilMs = 0L
                runCatching { onRecovered() }
                    .onFailure { logSafe { Log.w(TAG, "monitor: onRecovered failed", it) } }
            }
            // Offline, getUpdates is silent because nothing can reach Telegram, not because the
            // loop is stuck: restarting cannot help, and the restarts used to hit the flap
            // ceiling and escalate to a service restart that ended the bot after ~12 minutes.
            if (!isNetworkUsable()) {
                wasOffline = true
                continue
            }
            if (wasOffline) {
                // Back online: reconnect at once instead of waiting out a stall, and start a
                // fresh flap window.
                wasOffline = false
                windowStartMs = nowMs
                restartsInWindow = 0
                logSafe { Log.i(TAG, "monitor: network is back - restarting the poll loop") }
                runCatching { restartPollLoop() }
                    .onFailure { logSafe { Log.w(TAG, "monitor: restartPollLoop failed", it) } }
                tracker.resetBaseline()
                continue
            }
            // Backing off after an escalation: the poll loop keeps retrying on its own meanwhile.
            if (nowMs < cooldownUntilMs) continue
            // Slide the flap window forward; reset the in-window counter when it expires.
            if (nowMs - windowStartMs > TelegramPollStallTracker.FLAP_WINDOW_MS) {
                windowStartMs = nowMs
                restartsInWindow = 0
            }
            val stalled = tracker.isStalled(stallThresholdMs)
            when (decide(stalled, restartsInWindow)) {
                Action.NONE -> Unit
                Action.RESTART_POLL_LOOP -> {
                    logSafe {
                        Log.w(
                            TAG,
                            "monitor: poll stalled for ${tracker.millisSinceLastUpdate()}ms — restarting poll loop"
                        )
                    }
                    tracker.onPollLoopRestarted()
                    restartsInWindow++
                    runCatching { restartPollLoop() }
                        .onFailure { logSafe { Log.w(TAG, "monitor: restartPollLoop failed", it) } }
                    // Reset the baseline so the next tick doesn't immediately re-fire on the
                    // same stall while the fresh poll loop is warming up.
                    tracker.resetBaseline()
                }
                Action.ESCALATE -> {
                    escalations++
                    successesAtEscalation = tracker.successCount
                    val backoffMs = cooldownMs(escalations)
                    cooldownUntilMs = nowMs + backoffMs
                    logSafe {
                        Log.w(
                            TAG,
                            "monitor: poll loop flapping (${restartsInWindow} restarts in window) — " +
                                "escalation $escalations, backing off ${backoffMs}ms",
                        )
                    }
                    runCatching { onEscalate() }
                        .onFailure { logSafe { Log.w(TAG, "monitor: onEscalate failed", it) } }
                    // A fresh flap window after the cooldown, so the next escalation needs
                    // another full round of failed recycles.
                    windowStartMs = nowMs
                    restartsInWindow = 0
                    tracker.resetBaseline()
                }
            }
        }
        logSafe { Log.i(TAG, "monitor: stopped") }
    }

    companion object {
        /** 2-minute cadence — see class kdoc. */
        const val CHECK_INTERVAL_MS = 2L * 60_000L

        /** Backoff after the [n]-th escalation of one outage: 5 minutes the first time, 15 after. */
        fun escalationCooldownMs(n: Int): Long = if (n <= 1) 5L * 60_000L else 15L * 60_000L
    }
}

/** A validated internet connection is up: Telegram is reachable in principle. */
internal fun telegramNetworkUsable(context: android.content.Context): Boolean =
    runCatching { validatedInternet(context) }
        .onFailure { logSafe { Log.w(TAG, "network check failed", it) } }
        .getOrDefault(true)

private fun validatedInternet(context: android.content.Context): Boolean {
    val cm = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return true
    val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
    return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}

/**
 * Run a [android.util.Log] call inside a guard so JVM unit tests — where `android.util.Log`
 * is an unmocked stub that throws — don't crash the monitor loop under test.
 */
private inline fun logSafe(block: () -> Unit) {
    runCatching { block() }
}

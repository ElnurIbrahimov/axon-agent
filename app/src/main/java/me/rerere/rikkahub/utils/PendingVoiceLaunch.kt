package me.rerere.rikkahub.utils

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Wire-up round - one-shot handoff for quick-entry voice launches (QS tile, voice shortcut,
 * home widget). In-memory only: a request made while the chat screen is ALREADY composed
 * must still start voice mode, so consumers observe [requests] - the counter re-runs a
 * composed screen's effect, which then CLAIMS the request.
 *
 * Delivery is claim-based ([claim]). The previous revision-compare approach
 * seeded every new ChatPage at 0, so ONE request made every later-opened chat auto-start
 * voice mode. A claim is consumed exactly once, by the first screen that handles it.
 */
object PendingVoiceLaunch {
    private val _requests = MutableStateFlow(0)

    /** Monotonic request counter; each increment re-runs observers so they can claim it. */
    val requests: StateFlow<Int> = _requests

    private val pendingClaims = AtomicInteger(0)

    fun request() {
        pendingClaims.incrementAndGet()
        _requests.value += 1
    }

    /**
     * Claims at most one pending request. Returns true when this call consumed a request
     * (start voice mode); every later call gets false until the next [request].
     */
    fun claim(): Boolean {
        while (true) {
            val current = pendingClaims.get()
            if (current <= 0) return false
            if (pendingClaims.compareAndSet(current, current - 1)) return true
        }
    }
}

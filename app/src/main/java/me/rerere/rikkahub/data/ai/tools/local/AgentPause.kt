package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * P6 - the owner can take the phone back at any time. A tap of the owner's own while the agent works
 * (a click the agent did not cause) pauses it, and so does the pill's Pause; the next screen action
 * waits for Resume (or gives the model a "the owner took over" answer). The agent's own clicks are
 * told apart by its action window: from the moment an action starts until its screen settles, not by
 * a fixed delay.
 */
object AgentPause {
    /** Why the agent stopped. */
    const val OWNER_TOUCH = "owner_touch"
    const val OWNER_BUTTON = "owner_button"

    /** How long a screen action waits for Resume before answering that the owner took over. */
    const val MAX_WAIT_MS = 120_000L

    /** A click this soon after an action settled is still that action's (late event delivery). */
    const val LATE_EVENT_GRACE_MS = 300L

    private val _paused = MutableStateFlow<String?>(null)

    /** The reason the agent is paused, or null while it may act. */
    val paused: StateFlow<String?> = _paused.asStateFlow()

    private val acting = AtomicInteger(0)

    @Volatile private var lastActionEndMs = Long.MIN_VALUE / 2

    fun pause(reason: String) {
        _paused.value = reason
    }

    fun resume() {
        _paused.value = null
    }

    val isPaused: Boolean get() = _paused.value != null

    /** An agent action starts (a gesture, a click, typing): clicks until it settles are the agent's. */
    fun beginAction() {
        acting.incrementAndGet()
    }

    fun endAction(nowMs: Long) {
        lastActionEndMs = nowMs
        acting.updateAndGet { (it - 1).coerceAtLeast(0) }
    }

    fun isAgentAction(nowMs: Long): Boolean = acting.get() > 0 || nowMs - lastActionEndMs < LATE_EVENT_GRACE_MS

    /**
     * A click on the screen: while the agent works, one it did not cause is the owner's hand, and the
     * agent pauses. Clicks in Axon itself (the pill's own buttons) never count.
     */
    fun onViewClicked(packageName: String?, nowMs: Long, agentWorking: Boolean, ownPackagePrefix: String) {
        if (!agentWorking || isPaused) return
        if (packageName != null && packageName.startsWith(ownPackagePrefix)) return
        if (isAgentAction(nowMs)) return
        pause(OWNER_TOUCH)
    }

    /** Waits until the agent may act; false when still paused after [timeoutMs]. */
    suspend fun awaitResumed(timeoutMs: Long = MAX_WAIT_MS): Boolean {
        if (!isPaused) return true
        // The awaited value is itself null (not paused), so the block answers true, not that value.
        return withTimeoutOrNull(timeoutMs) {
            _paused.first { it == null }
            true
        } ?: false
    }

    /** Test seam: back to the start state. */
    internal fun reset() {
        _paused.value = null
        acting.set(0)
        lastActionEndMs = Long.MIN_VALUE / 2
    }
}

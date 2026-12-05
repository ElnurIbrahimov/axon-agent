package me.rerere.locallm.litert

/**
 * One generation's lifetime, shared by the SDK's callbacks and the flow collecting them.
 *
 * When the collector goes away first (Stop, or the screen closing), the turn is abandoned: the
 * runtime lock is released right after, and the next turn may already be using the Conversation,
 * so a callback still on its way from the native side must not touch shared state. Everything
 * runs under the guard's own lock, so "finished" and "abandoned" can never both win.
 */
internal class TurnGuard {
    private var finished = false
    private var abandoned = false

    /** Runs [block] for a callback of a live turn; null (block skipped) once it was abandoned. */
    fun <T> ifLive(block: () -> T): T? = synchronized(this) { if (abandoned) null else block() }

    /** The SDK reported the end of the turn: runs [block] unless it was abandoned. Returns whether it ran. */
    fun finish(block: () -> Unit): Boolean = synchronized(this) {
        if (abandoned) return false
        finished = true
        block()
        true
    }

    /** The collector went away. True when the generation had not finished and must be cancelled. */
    fun abandon(): Boolean = synchronized(this) {
        if (finished) return false
        abandoned = true
        true
    }
}

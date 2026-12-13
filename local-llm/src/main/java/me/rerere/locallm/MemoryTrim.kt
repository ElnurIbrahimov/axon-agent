package me.rerere.locallm

/**
 * What an on-device engine does when Android asks the app for memory back (onTrimMemory at
 * TRIM_MEMORY_BACKGROUND or above). From Android 14 that comes each time the app's process is
 * cached, which is at every switch to another app: a chat whose prompt the engine keeps warm would
 * be read again from the start at its next turn, minutes on a phone, after every glance at another
 * app. So a warm chat keeps its model a short while longer, and memory nothing warm holds goes now.
 */
object MemoryTrim {

    /** The longest a warm chat keeps its model after Android asked for memory. */
    const val WARM_CHAT_GRACE_MS: Long = 5 * 60 * 1000L

    /**
     * Milliseconds until the engine gives its memory back after Android asked: none without a warm
     * chat ([holdsChat] false); with one, what is left of its idle hold ([remainingHoldMs]), and at
     * most [graceMs]. Never later than the hold would have ended anyway.
     */
    fun releaseDelayMs(holdsChat: Boolean, remainingHoldMs: Long, graceMs: Long = WARM_CHAT_GRACE_MS): Long =
        if (!holdsChat) 0L else remainingHoldMs.coerceIn(0L, graceMs.coerceAtLeast(0L))
}

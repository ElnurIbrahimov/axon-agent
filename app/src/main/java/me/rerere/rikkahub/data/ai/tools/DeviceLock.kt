package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.uuid.Uuid

/**
 * One agent at a time drives the phone's screen. Two agents tapping and swiping at once
 * (two room members, or a room and another chat) wreck each other's work, so a screen tool
 * first takes the phone: free, already this agent's, or its last holder went quiet for
 * [LEASE_MS]. A busy phone is waited for up to [WAIT_MS], then refused with a reason the
 * agent can act on. The holder keeps it between its steps (the lease restarts with each
 * action) and gives it back when its turn ends.
 */
object DeviceLock {

    /** Tools that drive the screen (taps, swipes, typing into other apps, opening apps). */
    val SCREEN_TOOLS: Set<String> = setOf(
        "tap", "long_press", "swipe", "scroll", "global_action", "launch_app", "launch_activity",
        "open_url", "click_node", "set_text", "wake_screen",
        // F8 - typing drives the screen as much as tapping does: two agents typing into one field
        // garble it.
        "keyboard_type", "keyboard_press_key", "keyboard_delete", "keyboard_clear",
        "keyboard_set_cursor", "keyboard_select_range",
    )

    const val LEASE_MS = 120_000L
    const val WAIT_MS = 90_000L
    private const val POLL_MS = 500L

    /** Who holds the phone: [key] is "conversation/member", [label] how it is named to others. */
    data class Holder(val key: String, val label: String, val untilMs: Long = 0)

    private val state = MutableStateFlow<Holder?>(null)

    /** The current holder (for status lines); null when the phone is free. */
    val holder: StateFlow<Holder?> = state.asStateFlow()

    fun keyOf(conversationId: Uuid?, member: Uuid?): String = "${conversationId ?: "-"}/${member ?: "-"}"

    /**
     * Takes (or keeps) the phone for [who], waiting up to [waitMs] while someone else holds it.
     * @return null when it is now [who]'s, else the holder it gave up waiting on.
     */
    suspend fun take(who: Holder, waitMs: Long = WAIT_MS, nowMs: () -> Long = System::currentTimeMillis): Holder? {
        val deadline = nowMs() + waitMs
        while (true) {
            val blocker = tryTake(who, nowMs())
            if (blocker == null) return null
            if (nowMs() >= deadline) return blocker
            delay(POLL_MS)
        }
    }

    /** One attempt: null when taken, else who holds it. */
    @Synchronized
    fun tryTake(who: Holder, nowMs: Long): Holder? {
        val current = state.value
        if (current == null || current.key == who.key || current.untilMs <= nowMs) {
            state.value = who.copy(untilMs = nowMs + LEASE_MS)
            return null
        }
        return current
    }

    /** [key]'s turn ended: the phone is free again (no-op when someone else holds it). */
    @Synchronized
    fun release(key: String) {
        if (state.value?.key == key) state.value = null
    }
}

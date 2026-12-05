package me.rerere.rikkahub.data.lock

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Whether the owner has unlocked the locked chats in this visit. It locks again as soon as the
 * app leaves the screen (AxonApp watches the process lifecycle).
 */
object LockSession {
    private val state = MutableStateFlow(false)
    val unlocked: StateFlow<Boolean> = state

    fun unlock() {
        state.value = true
    }

    fun lock() {
        state.value = false
    }
}

package me.rerere.rikkahub.data.lock

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The chats the owner locked. Lists, searches, recents, the widget, notifications, the bubble
 * and the AI's chat tools leave them out; the chat itself opens behind a fingerprint or PIN.
 * It is a privacy lock for the screen: the database itself is not encrypted.
 *
 * Kept in Settings (so backups carry it) and mirrored here for the readers that have no
 * settings at hand. A change is written here first, so the lists that reload next see it.
 */
object LockedChats {
    private val state = MutableStateFlow<Set<String>>(emptySet())
    val ids: StateFlow<Set<String>> = state

    fun isLocked(conversationId: String): Boolean = conversationId in state.value

    private val ready = MutableStateFlow(false)

    /** False until the stored list was read: an empty set before that means "not known yet". */
    val loaded: StateFlow<Boolean> = ready

    fun replace(ids: Set<String>) {
        state.value = ids
        ready.value = true
    }

    /** Locks [id] here at once; the caller stores it too. Says nothing about [loaded]. */
    fun add(id: String) {
        state.update { it + id }
    }

    /**
     * True once the stored list was read, waiting up to [timeoutMs] for it at a cold start; false
     * when it never came. A reader that must not show a locked chat returns nothing on false.
     */
    suspend fun awaitLoaded(timeoutMs: Long = 5_000): Boolean =
        loaded.value || withTimeoutOrNull(timeoutMs) { loaded.first { it } } != null

    internal fun resetForTest() {
        state.value = emptySet()
        ready.value = false
    }
}

/** The locked list after [id] is locked or unlocked. */
fun toggledLocks(current: List<String>, id: String, locked: Boolean): List<String> =
    if (locked) (current - id) + id else current - id

package me.rerere.rikkahub.testsupport.chat

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner

/**
 * Whether the app is in front, for a test where it decides something (a notice goes out only while
 * he is elsewhere). The state is one object for the whole test process, and a test that opened an
 * activity can leave it "in front": such a test sets it first and puts it back with [restore].
 */
internal class AppForeground {
    private val process = ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry
    private val before = process.currentState

    fun set(inFront: Boolean) {
        process.currentState = if (inFront) Lifecycle.State.STARTED else Lifecycle.State.CREATED
    }

    fun restore() {
        // A process that never opened anything cannot go back to that: it stays in the background.
        if (before.isAtLeast(Lifecycle.State.CREATED)) process.currentState = before
    }
}

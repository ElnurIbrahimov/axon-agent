package me.rerere.rikkahub.workflow.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException

/**
 * One action at a time from a button. A second tap on Run now used to start a second run, and a
 * test run that threw left the button stuck on "running" or crashed the app.
 */
internal class OneAtATime {
    var busy by mutableStateOf(false)
        private set

    /** Null when an action is already running; otherwise its result, a failure instead of a throw. */
    suspend fun <T> run(block: suspend () -> T): Result<T>? {
        if (busy) return null
        busy = true
        return try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("OneAtATime", "action failed", e)
            Result.failure(e)
        } finally {
            busy = false
        }
    }
}

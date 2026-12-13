package me.rerere.llamacpp

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import me.rerere.locallm.MemoryTrim
import java.util.concurrent.atomic.AtomicReference

/**
 * Gives back the memory the model [runtime] has loaded holds when nothing uses it: its weights (the
 * CPU backend repacks them into memory the system cannot drop), its cache and its compute buffers,
 * gigabytes for the rest of the process's life after a single chat or helper call otherwise. It goes
 * [idleMs] after the last use ended ([useEnded]), when Android asks for memory ([memoryLow]), and
 * before another on-device engine loads ([release] with [Reason.OTHER_ENGINE]). A saved prompt start
 * ([PromptStarts]) keeps the next cold turn's read of the shared start a file load.
 *
 * A chat whose prompt is still warm ([LlamaCppRuntime.holdsChat]) is spared: Android's request
 * shortens what is left of its hold to at most [warmGraceMs] ([MemoryTrim]), since from Android 14
 * that request comes at every switch to another app, and another engine's load leaves it alone.
 *
 * A use is a chat, a helper's call or a speed test, from before it waits for [loadMutex] to its end
 * ([useStarted], [useEnded]). Every load and every generation runs under that lock, so the model
 * never goes while one is under way, nor between a load and the generation it was made for: an
 * unload only happens with no use counted and the lock free, and holds the lock while it runs. When
 * another holder has the lock (a delete, the saved-starts switch), it tries again [retryMs] later.
 */
internal class IdleUnload(
    private val runtime: LlamaCppRuntime,
    private val loadMutex: Mutex,
    private val loadedPath: AtomicReference<String?>,
    private val scope: CoroutineScope,
    private val idleMs: Long = CHAT_HOLD_IDLE_MS,
    private val warmGraceMs: Long = MemoryTrim.WARM_CHAT_GRACE_MS,
    private val retryMs: Long = LOCK_RETRY_MS,
    /** Monotonic milliseconds, the clock the timers below run on. */
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val onUnloaded: (Reason) -> Unit = {},
) {

    /** Why the model was unloaded. */
    enum class Reason { IDLE, MEMORY, OTHER_ENGINE }

    private val lock = Any()

    /** Uses begun and not ended. Guarded by [lock]. */
    private var uses = 0

    /** The unload waiting to run, if any. Guarded by [lock]. */
    private var timer: Job? = null

    /** When [timer] runs ([clockMs]). Guarded by [lock]. */
    private var timerAtMs = 0L

    /** Android asked for memory while a use ran: it is answered as the last one ends. Guarded by [lock]. */
    private var memoryAskedDuringUse = false

    /** A chat, a helper's call or a speed test begins, before it waits for the load lock: an unload
     *  waiting to run is called off. Pair it with [useEnded]. */
    fun useStarted() {
        synchronized(lock) {
            uses++
            timer?.cancel()
            timer = null
        }
    }

    /** The use [useStarted] announced ended, however it ended: the idle clock starts again once no
     *  use is left, or, when Android asked for memory meanwhile, its request is answered now. */
    fun useEnded() {
        val asked = synchronized(lock) {
            uses = (uses - 1).coerceAtLeast(0)
            if (uses > 0) return
            val asked = memoryAskedDuringUse
            memoryAskedDuringUse = false
            if (!asked) schedule(idleMs, Reason.IDLE)
            asked
        }
        if (asked) answerMemoryRequest()
    }

    /** Android asked for memory back (from Android 14, at every switch to another app): see
     *  [answerMemoryRequest], or as the use under way ends. Returns at once. */
    fun memoryLow() {
        val busy = synchronized(lock) {
            if (uses > 0) memoryAskedDuringUse = true
            uses > 0
        }
        if (!busy) answerMemoryRequest()
    }

    /**
     * The model goes now, unless a chat's prompt is warm: then it goes once what is left of the
     * chat's hold has passed, and at most [warmGraceMs] from now ([MemoryTrim.releaseDelayMs]).
     */
    private fun answerMemoryRequest() {
        if (runtime.holdsChat()) {
            synchronized(lock) {
                if (uses > 0) return
                val remaining = if (timer != null) timerAtMs - clockMs() else idleMs
                val delayMs = MemoryTrim.releaseDelayMs(holdsChat = true, remainingHoldMs = remaining, graceMs = warmGraceMs)
                if (timer == null || delayMs < remaining) schedule(delayMs, Reason.MEMORY)
            }
        } else {
            scope.launch { releaseOrRetry(Reason.MEMORY, fromTimer = false) }
        }
    }

    /**
     * Unloads the model now, unless a use is under way or waiting, or another holder of the load
     * lock (a delete, the saved-starts switch) has it; for another engine's load, also while a
     * chat's prompt is warm. True when it went. A use that begins meanwhile waits for the lock and
     * loads the model again. An unload timer left behind finds nothing loaded and does nothing: a
     * use calls it off first.
     */
    suspend fun release(reason: Reason): Boolean {
        if (inUse(reason) || !loadMutex.tryLock()) return false
        try {
            if (inUse(reason) || runtime.loadedModelPath == null) return false
            // Whole or not at all: a use that calls the idle clock off meanwhile must not leave the
            // provider thinking nothing is loaded while the model still is.
            withContext(io + NonCancellable) {
                loadedPath.set(null)
                runtime.unload()
            }
        } finally {
            loadMutex.unlock()
        }
        onUnloaded(reason)
        return true
    }

    private fun inUse(reason: Reason): Boolean =
        synchronized(lock) { uses > 0 } || runtime.chatInFlight() ||
            (reason == Reason.OTHER_ENGINE && runtime.holdsChat())

    /**
     * [release]; when it could not because another holder of the load lock had it, it tries again
     * [retryMs] later, unless an unload already waits to run sooner ([fromTimer] says this is that
     * one). A use under way starts the idle clock itself as it ends.
     */
    private suspend fun releaseOrRetry(reason: Reason, fromTimer: Boolean) {
        if (release(reason)) return
        synchronized(lock) {
            if (uses > 0 || runtime.loadedModelPath == null) return
            if (fromTimer || timer == null || timerAtMs > clockMs() + retryMs) schedule(retryMs, reason)
        }
    }

    /** The model goes [delayMs] from now, for [reason], in place of any unload waiting. Called under [lock]. */
    private fun schedule(delayMs: Long, reason: Reason) {
        timer?.cancel()
        timerAtMs = clockMs() + delayMs
        timer = scope.launch {
            delay(delayMs)
            releaseOrRetry(reason, fromTimer = true)
        }
    }

    companion object {
        /** How soon an unload the load lock kept from running tries again. */
        const val LOCK_RETRY_MS: Long = 30_000L
    }
}

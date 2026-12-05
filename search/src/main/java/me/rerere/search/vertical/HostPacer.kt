package me.rerere.search.vertical

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Keeps calls to one host at least [spacingMs] apart; the shared, unauthenticated quotas need it. */
internal class HostPacer(
    private val spacingMs: (String) -> Long,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    private val lastCall = HashMap<String, Long>()
    private val lock = Mutex()

    suspend fun await(host: String) {
        // Reserve this host's next slot under the lock, wait outside it: one slow host must not
        // hold up the others.
        val (previous, slot, wait) = lock.withLock {
            val now = clock()
            val previous = lastCall[host]
            val slot = maxOf(now, (previous ?: 0L) + spacingMs(host))
            lastCall[host] = slot
            Triple(previous, slot, slot - now)
        }
        if (wait <= 0) return
        try {
            sleep(wait)
        } catch (e: CancellationException) {
            // A caller cancelled while waiting never calls: give its slot back, unless a later
            // caller has booked past it, so the next caller does not wait for a call that never ran.
            withContext(NonCancellable) {
                lock.withLock {
                    if (lastCall[host] == slot) {
                        if (previous == null) lastCall.remove(host) else lastCall[host] = previous
                    }
                }
            }
            throw e
        }
    }
}

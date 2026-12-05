package me.rerere.search.net

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import me.rerere.common.backoff.exponentialBackoffMs
import me.rerere.search.SearchRetryableException
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-engine in-flight cap + shared backoff.
 *
 * A research run fires several searches in parallel (and the chat tool can run parallel
 * safe searches too). Free engines (DDG/Bing/SearXNG) answer anti-bot challenges far more
 * aggressively when hit by a burst, so the whole app funnels every attempt for one engine
 * through a small semaphore. Failures also arm a per-engine exponential cooldown shared by
 * every caller, so a challenge storm backs off once instead of N parallel retries.
 *
 * Process-lifetime state by design (same convention as the per-engine circuit breakers);
 * pure decision pieces are exposed for tests.
 */
object SearchEngineGate {

    /** Research/chat parallel searches per engine are capped at 2 in-flight. */
    const val MAX_IN_FLIGHT_PER_ENGINE = 2

    const val BASE_BACKOFF_MS = 2_000L
    const val MAX_BACKOFF_MS = 60_000L

    private val permits = ConcurrentHashMap<String, Semaphore>()

    private data class BackoffState(var consecutiveFailures: Int = 0, var untilMs: Long = 0L)

    private val backoff = ConcurrentHashMap<String, BackoffState>()

    /** Pure - exponential cooldown for a given consecutive-failure count. */
    fun backoffMillisFor(failures: Int): Long =
        exponentialBackoffMs(failures, BASE_BACKOFF_MS, MAX_BACKOFF_MS)

    fun cooldownRemainingMs(engineId: String, nowMs: Long = System.currentTimeMillis()): Long {
        val state = backoff[engineId] ?: return 0L
        return (state.untilMs - nowMs).coerceAtLeast(0L)
    }

    /** Record a retryable failure: arms/extends the shared cooldown, returns it. */
    fun recordFailure(engineId: String, nowMs: Long = System.currentTimeMillis()): Long {
        val state = backoff.computeIfAbsent(engineId) { BackoffState() }
        synchronized(state) {
            state.consecutiveFailures += 1
            val cooldown = backoffMillisFor(state.consecutiveFailures)
            state.untilMs = nowMs + cooldown
            return cooldown
        }
    }

    fun recordSuccess(engineId: String) {
        backoff[engineId]?.let { state ->
            synchronized(state) {
                state.consecutiveFailures = 0
                state.untilMs = 0L
            }
        }
    }

    /** Test seam: forget all cooldowns and permits. */
    internal fun reset() {
        backoff.clear()
        permits.clear()
    }

    /**
     * Run [block] for [engineId] under the per-engine in-flight cap. A currently-cooling
     * engine fails fast with a [SearchEngineCoolingDownException] instead of firing another
     * request; failures recorded by the caller through [recordFailure] arm the shared
     * cooldown. The semaphore is always released, including cancellation.
     */
    suspend fun <T> run(
        engineId: String,
        block: suspend () -> Result<T>,
    ): Result<T> {
        val remaining = cooldownRemainingMs(engineId)
        if (remaining > 0) {
            return Result.failure(SearchEngineCoolingDownException(engineId, remaining))
        }
        val semaphore = permits.computeIfAbsent(engineId) { Semaphore(MAX_IN_FLIGHT_PER_ENGINE) }
        return semaphore.withPermit { block() }
    }
}

/** Retryable: the engine is in a shared cooldown window; the chain may try another engine. */
class SearchEngineCoolingDownException(engineId: String, remainingMs: Long) :
    SearchRetryableException(
        "search engine $engineId is cooling down after repeated failures " +
            "(${((remainingMs + 999) / 1000).coerceAtLeast(1)}s remaining)",
    )

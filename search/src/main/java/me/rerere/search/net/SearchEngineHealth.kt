package me.rerere.search.net

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Ops round - process-lifetime per-engine health, fed by `runSearchChain` every time a
 * candidate answers or fails. Purely observational: the per-engine circuit breakers stay
 * authoritative for gating; this is what the Settings surface reads so a user can see
 * which configured engines are actually working in this session.
 */
object SearchEngineHealth {

    enum class State { HEALTHY, DEGRADED, FAILING }

    data class Snapshot(
        val state: State,
        val lastOkAtMs: Long?,
        val lastFailAtMs: Long?,
        val lastReason: String?,
        val consecutiveFailures: Int,
    )

    private const val FAILING_THRESHOLD = 3

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val _snapshots = MutableStateFlow<Map<String, Snapshot>>(emptyMap())

    /** Current health per engine id; recomputed on every record. */
    val snapshots: StateFlow<Map<String, Snapshot>> = _snapshots.asStateFlow()

    private data class Entry(
        var consecutiveFailures: Int = 0,
        var lastOkAtMs: Long? = null,
        var lastFailAtMs: Long? = null,
        var lastReason: String? = null,
    )

    fun recordSuccess(engineId: String, atMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val entry = entries.getOrPut(engineId) { Entry() }
            entry.consecutiveFailures = 0
            entry.lastOkAtMs = atMs
            publish()
        }
    }

    fun recordFailure(engineId: String, reason: String, atMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val entry = entries.getOrPut(engineId) { Entry() }
            entry.consecutiveFailures += 1
            entry.lastFailAtMs = atMs
            entry.lastReason = reason
            publish()
        }
    }

    /** Test seam: drop all state. */
    internal fun reset() {
        synchronized(lock) {
            entries.clear()
            _snapshots.value = emptyMap()
        }
    }

    private fun publish() {
        _snapshots.value = entries.mapValues { (_, entry) ->
            Snapshot(
                state = when {
                    entry.consecutiveFailures >= FAILING_THRESHOLD -> State.FAILING
                    entry.consecutiveFailures > 0 -> State.DEGRADED
                    else -> State.HEALTHY
                },
                lastOkAtMs = entry.lastOkAtMs,
                lastFailAtMs = entry.lastFailAtMs,
                lastReason = entry.lastReason,
                consecutiveFailures = entry.consecutiveFailures,
            )
        }
    }
}

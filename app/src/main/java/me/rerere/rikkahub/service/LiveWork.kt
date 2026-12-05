package me.rerere.rikkahub.service

import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * Work running in THIS process right now.
 *
 * The launch sweeps that clean up after a dead process run at the app's first foreground, which
 * can be hours or days after the process started (the Telegram service keeps it alive). They used
 * to read "running" in the database as "left over from a crash": a workflow still running was
 * resumed a second time (its steps ran twice) or failed as process_lost, research still running
 * was marked interrupted, and ledger rows were flipped. Every sweep now skips what is registered
 * here, and checkpoints carry [epoch] so a sweep can tell this process's from a dead one's.
 */
object LiveWork {
    enum class Kind { LEDGER_RUN, CRON_RUN }

    /** A random id for this process; stamped into workflow checkpoints when they are written. */
    val epoch: String = Uuid.random().toString()

    private val live = ConcurrentHashMap.newKeySet<String>()

    private fun key(kind: Kind, id: String) = "${kind.name}:$id"

    fun register(kind: Kind, id: String) {
        live += key(kind, id)
    }

    fun unregister(kind: Kind, id: String) {
        live -= key(kind, id)
    }

    fun isLive(kind: Kind, id: String): Boolean = key(kind, id) in live

    fun liveIds(kind: Kind): Set<String> {
        val prefix = "${kind.name}:"
        return live.filter { it.startsWith(prefix) }.mapTo(HashSet()) { it.removePrefix(prefix) }
    }

    internal fun clearForTest() = live.clear()
}

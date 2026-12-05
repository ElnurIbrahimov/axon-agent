package me.rerere.rikkahub.room

import kotlinx.coroutines.delay
import kotlin.uuid.Uuid

/**
 * N4, a chat room: replies stream at the same time, each in its own bubble, but no member starts
 * showing within [gapMs] of the one before it, the way people never start typing at the very same
 * instant. A member that has started keeps showing; the order on screen is the order they started.
 *
 * Thread-safe; members ask from their own coroutines.
 */
class RoomStagger(
    private val gapMs: Long = GAP_MS,
    /** A monotonic clock: a wall-clock step back (a time sync) would hold every reply for its size. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val lock = Any()
    private val started = LinkedHashMap<Uuid, Long>()
    private var lastStart: Long? = null

    /** May [member] show now? True records its start (and stays true for it); false: wait [waitMs]. */
    fun tryStart(member: Uuid): Boolean = synchronized(lock) {
        if (member in started) return@synchronized true
        val now = clock()
        if (lastStart?.let { now - it < gapMs } == true) return@synchronized false
        started[member] = now
        lastStart = now
        true
    }

    /** How long [member] still waits before it may start showing (0 = now, or already started). */
    fun waitMs(member: Uuid): Long = synchronized(lock) {
        if (member in started) return@synchronized 0L
        val last = lastStart ?: return@synchronized 0L
        (last + gapMs - clock()).coerceAtLeast(0L)
    }

    /** Waits for [member]'s place, then records its start: a reply shown whole at the end of its turn. */
    suspend fun awaitStart(member: Uuid) {
        while (!tryStart(member)) delay(waitMs(member).coerceAtLeast(1L))
    }

    fun hasStarted(member: Uuid): Boolean = synchronized(lock) { member in started }

    /** The members that started showing, in order. */
    fun order(): List<Uuid> = synchronized(lock) { started.keys.toList() }

    companion object {
        /** No member starts showing within this long of the one before it. */
        const val GAP_MS = 600L
    }
}

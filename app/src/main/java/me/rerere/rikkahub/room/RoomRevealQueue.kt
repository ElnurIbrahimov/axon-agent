package me.rerere.rikkahub.room

import kotlinx.coroutines.CompletableDeferred
import kotlin.math.roundToLong
import kotlin.uuid.Uuid

/**
 * One reply on screen at a time. The members of a round still work at the same time, but only
 * one of them streams on screen (it holds the floor). Every other reply is held until its turn
 * ends; then the finished replies are settled one at a time, in the order they finished: each is
 * compared with what is already shown (a repeat becomes "agrees" before anyone sees it), then
 * revealed: it types in at reading pace ([typeInMs]) while it still holds the floor, so the next
 * one waits (its member is [readyNext]).
 *
 * Settling one at a time is also what keeps two members who finish at the same moment from both
 * posting the same point: the second one is compared with the first one's reply (bug B2).
 *
 * Thread-safe; members call it from their own coroutines.
 */
class RoomRevealQueue(
    /** The floor or the queue changed: the new [upNext] (the room's "up next" row) and [readyNext]. */
    private val onChange: (upNext: List<Uuid>, readyNext: Uuid?) -> Unit = { _, _ -> },
) {
    /** How a member's reply may reach the screen. */
    enum class Stream {
        /** Streams on screen whenever nobody else holds the floor (a lead, a hand-off). */
        LIVE,

        /** Streams on screen only if nothing of the round is shown yet (a blind wave). */
        FIRST_ONLY,

        /** Never streams: shown when its turn ends, typing in (a chime-in, read after the lead). */
        HELD,
    }

    private val lock = Any()
    private var floor: Uuid? = null
    private var anyShown = false
    private val policy = HashMap<Uuid, Stream>()
    private val waiting = ArrayList<Waiter>()

    /** A finished reply waiting its turn; [ready]: it will show as words (its member's face is lit). */
    private class Waiter(val member: Uuid, val gate: CompletableDeferred<Unit>, val ready: Boolean)

    /** Members whose reply is held back (in the order they were held). */
    private val held = LinkedHashSet<Uuid>()

    /** A member starts a turn. */
    fun join(member: Uuid, stream: Stream) {
        synchronized(lock) {
            policy[member] = stream
            if (stream == Stream.HELD) held += member else held -= member
        }
        notifyChange()
    }

    /**
     * The member's first visible words are ready: may they stream on screen now? True takes the
     * floor until the member is [done]; false holds the reply until its turn ends.
     */
    fun mayStream(member: Uuid): Boolean {
        var changed = false
        val allowed = synchronized(lock) {
            if (floor == member) return@synchronized true
            val ok = floor == null && when (policy[member] ?: Stream.LIVE) {
                Stream.LIVE -> true
                Stream.FIRST_ONLY -> !anyShown
                Stream.HELD -> false
            }
            if (ok) {
                floor = member
                held -= member
                changed = true
            } else if (held.add(member)) {
                changed = true
            }
            ok
        }
        if (changed) notifyChange()
        return allowed
    }

    /**
     * The member's turn ended: suspends until it is its turn to settle (at once when nobody is
     * ahead of it). Cancelling the wait gives up the place; [done] must still be called.
     * [ready]: its reply will show as words, not a pass, a reaction or a failure ([readyNext]).
     */
    suspend fun awaitTurn(member: Uuid, ready: Boolean = true) {
        val gate = synchronized(lock) {
            when {
                floor == member -> null
                floor == null -> {
                    floor = member
                    held -= member
                    null
                }
                else -> CompletableDeferred<Unit>().also { waiting += Waiter(member, it, ready) }
            }
        }
        notifyChange()
        gate?.await()
    }

    /**
     * The member's reply is settled (shown, folded, or dropped), or its turn ended without one.
     * [shown]: a reply of the round is now on screen. The next finished member settles.
     */
    fun done(member: Uuid, shown: Boolean) {
        val next = synchronized(lock) {
            if (shown) anyShown = true
            held -= member
            waiting.removeAll { it.member == member }
            if (floor != member) return@synchronized null
            floor = null
            waiting.removeFirstOrNull()?.also { next ->
                floor = next.member
                held -= next.member
            }
        }
        next?.gate?.complete(Unit)
        notifyChange()
    }

    /**
     * Who comes after the reply on screen, in order: finished replies waiting their turn, then
     * held members still writing.
     */
    fun upNext(): List<Uuid> = synchronized(lock) { upNextLocked() }

    /**
     * The member whose finished reply is shown next and will show as words: its face shows a lit
     * rim. A pass, a reaction or a failure waiting ahead of it is never lit.
     */
    fun readyNext(): Uuid? = synchronized(lock) { readyLocked() }

    private fun readyLocked(): Uuid? = waiting.firstOrNull { it.ready }?.member

    private fun upNextLocked(): List<Uuid> {
        val queued = waiting.map { it.member }
        return queued + held.filter { it != floor && it !in queued }
    }

    private fun notifyChange() {
        val (next, ready) = synchronized(lock) { upNextLocked() to readyLocked() }
        onChange(next, ready)
    }

    companion object {
        /** Shorter than this a reply shows whole: a word or two do not type. */
        const val TYPE_IN_MIN_CHARS = 12

        /** The quickest type-in, for a sentence or less. */
        const val TYPE_IN_MIN_MS = 600L

        /** The longest type-in, however long the reply. */
        const val TYPE_IN_MAX_MS = 1_200L

        /** Up to this many characters a reply takes [TYPE_IN_MIN_MS]; from [TYPE_IN_LONG_CHARS], [TYPE_IN_MAX_MS]. */
        private const val TYPE_IN_SHORT_CHARS = 60
        private const val TYPE_IN_LONG_CHARS = 800

        /**
         * How long a reply of [chars] characters takes to type in when it is shown at its turn:
         * 0.6 s for a sentence, growing with its length to 1.2 s. 0 = it appears whole: a word or
         * two, or with system animations off ([reducedMotion]).
         */
        fun typeInMs(chars: Int, reducedMotion: Boolean = false): Long {
            if (reducedMotion || chars < TYPE_IN_MIN_CHARS) return 0L
            val along = ((chars - TYPE_IN_SHORT_CHARS).toDouble() / (TYPE_IN_LONG_CHARS - TYPE_IN_SHORT_CHARS)).coerceIn(0.0, 1.0)
            return TYPE_IN_MIN_MS + ((TYPE_IN_MAX_MS - TYPE_IN_MIN_MS) * along).roundToLong()
        }
    }
}

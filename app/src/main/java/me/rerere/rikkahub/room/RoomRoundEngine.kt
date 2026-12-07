package me.rerere.rikkahub.room

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.uuid.Uuid

/** How a member's turn ended. */
sealed interface TurnOutcome {
    data object Spoke : TurnOutcome
    data object Passed : TurnOutcome
    data object Reacted : TurnOutcome
    data object Duplicate : TurnOutcome
    data object Parked : TurnOutcome
    data class Failed(val error: Throwable?) : TurnOutcome
    data object Stopped : TurnOutcome
}

data class MemberTurnResult(
    val member: Uuid,
    val wake: RoomWake,
    val outcome: TurnOutcome,
    /** The member's posted message (Spoke / Duplicate / Parked). */
    val messageId: Uuid? = null,
    val text: String = "",
    /** When its first visible text arrived (orders the hand-offs of a wave). */
    val firstVisibleAtMs: Long? = null,
)

/** A colleague asked by name: [to] answers [sentence] next. */
data class HopRequest(val from: Uuid, val to: Uuid, val sentence: String, val sourceMessageId: Uuid?)

data class RoundOutcome(
    val results: List<MemberTurnResult>,
    val hopsUsed: Int,
    /** Hand-offs still asked for when the budget ran out (offered as "Let them continue"). */
    val leftOver: List<HopRequest>,
    val interrupted: Boolean,
    val budgetStopped: Boolean,
    /** A member asked the owner something only the owner can answer. */
    val askedOwner: Boolean,
)

/**
 * Runs one room round: the wave starts its members (each in its own coroutine, so one failing
 * never cancels the others; a room's message starts one member, a team step may start several);
 * the members who answer in turn follow one phase at a time ([Hooks.nextPhase]), each once
 * everyone before it is done. Then hand-offs run one at a time, a hand-off's own hand-off first.
 * Every limit is enforced here, not in a prompt: at most [RoomHopGuard]'s hops, never the same
 * pair back and forth twice, never a repeated request, and the owner's new message drops whatever
 * has not started or shown anything yet.
 *
 * The [Hooks] do the real work (a member turn in ChatService), so tests drive the whole round
 * with fakes.
 */
class RoomRoundEngine(
    private val hooks: Hooks,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    interface Hooks {
        /** Runs one member's turn to the end. */
        suspend fun runMember(request: MemberRun): MemberTurnResult

        /** What a finished reply asks of the room. */
        fun detect(result: MemberTurnResult): HopDetection

        /** Whether the room may spend on another hand-off (today's budget, the round's tokens). */
        fun budgetAllows(): Boolean

        /** Whether agents may hand off to each other at all in this room. */
        val agentTalk: Boolean

        /** Members waiting for a provider slot, before they start (the roster shows "up next"). */
        fun onQueued(member: Uuid) {}

        /** A member ended (the roster updates). */
        fun onFinished(result: MemberTurnResult) {}

        /** How many members may call one provider at once; null = no limit. */
        fun permitsFor(member: Uuid): Semaphore? = null

        /**
         * The runs that come once everyone running is done: the next member to answer in turn,
         * having read every answer before it. Asked again after each phase until it is empty (or
         * the round's phases run out), then the hand-offs follow. Empty = the wave is over (the
         * default).
         */
        suspend fun nextPhase(results: List<MemberTurnResult>): List<MemberRun> = emptyList()

        /**
         * Whether a started member has put anything on screen yet. The owner's new message stops
         * started members that have not: their answer would be to the old message. The default
         * says yes, so only members that never started are dropped.
         */
        fun hasShown(member: Uuid): Boolean = true
    }

    data class MemberRun(
        val wake: RoomWake,
        /** The first to answer reads nothing after his message; anyone after it sees what was said ([RoomInTurn.kindOf]). */
        val kind: RoomMemberTurn.Kind = kindFor(wake.reason),
        /** The message this turn answers (a hand-off's source, the first answer it read): its reaction lands there. */
        val hopSource: Uuid? = null,
        val request: String? = null,
        val hopsLeft: Int = 0,
        val noHandBack: Boolean = false,
        /** A reply's quoted text ("Hear X out": X's earlier words). */
        val note: String? = null,
        /** Team-task turns: the cue. */
        val task: String? = null,
    )

    companion object {
        /** A member answering in turn, or asked by a colleague, reads the round so far (it is shaped like a hand-off). */
        fun kindFor(reason: WakeReason): RoomMemberTurn.Kind = when (reason) {
            WakeReason.WAVE, WakeReason.EVERYONE, WakeReason.MENTIONED, WakeReason.REPLY, WakeReason.HOST, WakeReason.WHISPER,
            WakeReason.STANDUP, WakeReason.HEAR_OUT ->
                RoomMemberTurn.Kind.WAVE
            else -> RoomMemberTurn.Kind.HOP
        }

        /**
         * Phases a round may have when [run] is not told otherwise: one per member of the largest
         * room, each member answering in its own turn.
         */
        const val MAX_PHASES = RoomScheduler.MAX_MEMBERS
    }

    private sealed interface Event {
        data class Finished(val result: MemberTurnResult) : Event
        data object Interrupt : Event
    }

    @Volatile
    private var events: Channel<Event>? = null
    private val eventsLock = Any()
    private var interruptBeforeRun = false

    /**
     * The owner sent a new message: hand-offs, members not yet started and members with nothing
     * on screen yet are dropped. One that
     * arrives before [run] has opened its channel (the owner typing while the wave is prepared)
     * is kept for it: it used to be dropped, and the round's hand-offs ran over the owner.
     */
    fun interrupt() {
        synchronized(eventsLock) {
            val channel = events
            if (channel != null) channel.trySend(Event.Interrupt) else interruptBeforeRun = true
        }
    }

    suspend fun run(
        wave: List<MemberRun>,
        guard: RoomHopGuard = RoomHopGuard(),
        /** "Let them continue": the hand-offs left over from the last round, run before anything else. */
        pendingHops: List<HopRequest> = emptyList(),
        /** Phases the wave may have, its first included: a room's message has one per member answering in turn. */
        maxPhases: Int = MAX_PHASES,
    ): RoundOutcome = supervisorScope {
        val channel = Channel<Event>(Channel.UNLIMITED)
        synchronized(eventsLock) {
            events = channel
            if (interruptBeforeRun) {
                interruptBeforeRun = false
                channel.trySend(Event.Interrupt)
            }
        }
        val running = HashMap<Uuid, Job>()
        val wakeOf = HashMap<Uuid, RoomWake>()
        val started = HashSet<Uuid>()
        val results = mutableListOf<MemberTurnResult>()
        val hopQueue = ArrayDeque<HopRequest>()
        var waveDone = wave.isEmpty()
        var interrupted = false
        var budgetStopped = false
        var askedOwner = false

        fun start(run: MemberRun) {
            val member = run.wake.member
            wakeOf[member] = run.wake
            hooks.onQueued(member)
            running[member] = launch(dispatcher) {
                val result = try {
                    val permits = hooks.permitsFor(member)
                    if (permits == null) {
                        synchronized(started) { started += member }
                        hooks.runMember(run)
                    } else {
                        permits.withPermit {
                            synchronized(started) { started += member }
                            hooks.runMember(run)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    channel.trySend(Event.Finished(MemberTurnResult(member, run.wake, TurnOutcome.Stopped)))
                    throw cancelled
                } catch (failure: Exception) {
                    MemberTurnResult(member, run.wake, TurnOutcome.Failed(failure))
                }
                channel.send(Event.Finished(result))
            }
        }

        fun busy(): Set<Uuid> = running.keys + hopQueue.map { it.to }

        /** Hand-offs a finished reply asks for, admitted by the guard. */
        fun requestsFrom(result: MemberTurnResult): List<HopRequest> {
            if (result.outcome != TurnOutcome.Spoke) return emptyList()
            return when (val detected = hooks.detect(result)) {
                is HopDetection.Hop -> {
                    if (!guard.admit(result.member, detected.target, detected.sentence, busy())) {
                        emptyList()
                    } else {
                        listOf(HopRequest(result.member, detected.target, detected.sentence, result.messageId))
                    }
                }
                is HopDetection.NeedsOwner -> {
                    askedOwner = true
                    emptyList()
                }
                HopDetection.None -> emptyList()
            }
        }

        fun handle(event: Event) {
            when (event) {
                is Event.Finished -> {
                    val result = event.result
                    if (running.remove(result.member) == null) return
                    results += result
                    hooks.onFinished(result)
                    if (waveDone && !interrupted) {
                        requestsFrom(result).asReversed().forEach(hopQueue::addFirst)
                    }
                }
                Event.Interrupt -> {
                    interrupted = true
                    hopQueue.clear()
                    // Members still waiting for a provider slot never started, and members that
                    // started but have shown nothing yet would answer the old message: both are
                    // dropped ("wait, I meant…"). Those already writing on screen finish. They are
                    // settled here, not by their own "stopped" event: a member cancelled before
                    // its coroutine ran never sends one, and the round waited for it forever (an
                    // owner message right as a round began hung the room).
                    val notStarted = synchronized(started) { running.keys.filter { it !in started } }
                    val silent = running.keys.filter { it !in notStarted && !hooks.hasShown(it) }
                    (notStarted + silent).forEach { member ->
                        running.remove(member)?.cancel()
                        wakeOf[member]?.let { wake ->
                            val stopped = MemberTurnResult(member, wake, TurnOutcome.Stopped)
                            results += stopped
                            hooks.onFinished(stopped)
                        }
                    }
                }
            }
        }

        /** Events that arrived while the loop was waiting on something else. */
        fun drain() {
            while (true) handle(channel.tryReceive().getOrNull() ?: return)
        }

        pendingHops.forEach(hopQueue::addLast)
        wave.forEach(::start)
        var phases = 1

        while (true) {
            if (running.isEmpty()) {
                if (!waveDone) {
                    // Everyone before it is done, so the next member to answer in turn goes now,
                    // having read them (never after the owner cut in: it would answer the old message).
                    if (!interrupted && phases < maxPhases) {
                        phases++
                        val next = hooks.nextPhase(results.toList())
                        drain()
                        if (next.isNotEmpty() && !interrupted) {
                            if (hooks.budgetAllows()) {
                                next.forEach(::start)
                                continue
                            }
                            budgetStopped = true
                        }
                    }
                    waveDone = true
                    results.sortedBy { it.firstVisibleAtMs ?: Long.MAX_VALUE }
                        .forEach { result -> requestsFrom(result).forEach(hopQueue::addLast) }
                }
                // Nobody speaks over an approval waiting for him, hand-offs included.
                val parked = results.any { it.outcome == TurnOutcome.Parked }
                if (interrupted || askedOwner || !hooks.agentTalk || parked) hopQueue.clear()
                val next = hopQueue.removeFirstOrNull() ?: break
                if (guard.exhausted) {
                    hopQueue.addFirst(next)
                    break
                }
                if (!hooks.budgetAllows()) {
                    budgetStopped = true
                    hopQueue.clear()
                    break
                }
                guard.spend(next.from, next.to, next.sentence)
                start(
                    MemberRun(
                        wake = RoomWake(next.to, isLast = false, reason = WakeReason.ADDRESSED, addressedBy = next.from),
                        kind = RoomMemberTurn.Kind.HOP,
                        hopSource = next.sourceMessageId,
                        request = next.sentence,
                        hopsLeft = (guard.budget - guard.hopsUsed).coerceAtLeast(0),
                        noHandBack = guard.pairUsedUp(next.from, next.to),
                    )
                )
                continue
            }
            handle(channel.receive())
        }
        events = null
        channel.close()
        RoundOutcome(
            results = results,
            hopsUsed = guard.hopsUsed,
            leftOver = hopQueue.toList(),
            interrupted = interrupted,
            budgetStopped = budgetStopped,
            askedOwner = askedOwner,
        )
    }
}

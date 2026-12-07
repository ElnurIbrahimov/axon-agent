package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import kotlin.uuid.Uuid

/** His newest message in a room, as the in-turn plan reads it ([RoomInTurn.plan]). */
data class WaveInput(
    val text: String,
    val hasAttachments: Boolean = false,
    val members: List<Uuid>,
    val hostId: Uuid,
    val names: Map<Uuid, String>,
    val ownerName: String,
    val voiceOf: (Uuid) -> RoomVoice = { RoomVoice.NORMAL },
    /** The owner replied to this member's message. */
    val replyTo: Uuid? = null,
    /** The owner whispered to this member: it alone answers. */
    val whisperTo: Uuid? = null,
    /** "Hear X out": the owner asked to hear this member out (the round's lone dissenter). */
    val hearOut: Uuid? = null,
    /** Today's budget is used up: the host answers alone. */
    val capReached: Boolean = false,
    /** The last agent message before this one ([RoomInTurn.lastAgent]), for "ok" answering a question. */
    val lastAgent: Pair<Uuid, String>? = null,
    /**
     * The members who spoke in the room, the most recent first ([RoomInTurn.recentSpeakers]): the
     * others answer in turn, the one who spoke least recently first.
     */
    val recentSpeakers: List<Uuid> = emptyList(),
    /**
     * Whom the message is for, as the room's router read it ([RoomRouter]). Null: the hard rules
     * alone (@names and @everyone, [RoomInTurn.addressing]). A whisper, a reply, "Hear X out"
     * and today's budget are read from their own fields either way.
     */
    val addressing: RoomAddressing? = null,
)

/** Whom an owner message is for: what decides who answers once a whisper and "Hear X out" are ruled out. */
data class RoomAddressing(
    /** Room members the message is for, in order: the ones he @named, or the ones the router read. */
    val named: List<Uuid> = emptyList(),
    /** Every member answers, nobody passes: "@everyone", or the router read that he asks each of them. */
    val everyone: Boolean = false,
    /** A hello or goodbye to the group (the router reads it): everyone answers. */
    val greeting: Boolean = false,
)

/** What an owner message sets off in a room. */
sealed interface RoomTurnPlan {
    /**
     * These members answer, one at a time, in this order. The first answers him; each one after
     * it has read what was said before it (a blind vote, @everyone and the standup aside).
     */
    data class Turns(val wakes: List<RoomWake>) : RoomTurnPlan

    /** Only an acknowledgement: nobody answers; a heart goes on these members' last messages. */
    data class Ack(val heartFor: List<Uuid>) : RoomTurnPlan
}

/**
 * Who answers an owner message in a room, and in what order. Every room answers in turn, one
 * member at a time, the way a group chat goes:
 *
 *  1. a whisper -> that member alone; "Hear X out" -> X makes its case, then each other member
 *     answers it once, having read it;
 *  2. only an acknowledgement -> nobody (a heart), unless the last agent asked him a question;
 *  3. a reply to one member's message -> that member (plus anyone he @named), and only they;
 *  4. @everyone or "Decide:" -> every member, each without reading the others (a blind vote);
 *  5. @names -> those members, and only they; the members the router read ([WaveInput.addressing])
 *     answer first, then every other voiced member takes its own turn and may stay quiet;
 *  6. today's budget used up -> the host alone;
 *  7. a hello or goodbye to the group (the router read it) -> every voiced member says something back;
 *  8. otherwise the host answers first, then every other voiced member in turn, free to stay quiet.
 *
 * The members who take their own turn go least recently spoken first. A background worker's
 * result never reaches the plan: the round sends it back to the member that dispatched it
 * (ChatRoomParallel).
 */
object RoomInTurn {

    /** Turns whose member answers without reading the others: a blind vote, @everyone, the standup, a whisper. */
    val BLIND: Set<WakeReason> = setOf(WakeReason.EVERYONE, WakeReason.STANDUP, WakeReason.WHISPER)

    fun plan(input: WaveInput): RoomTurnPlan {
        val members = input.members
        input.whisperTo?.let { target ->
            // A whisper to a member who has left is answered by nobody: it used to fall through
            // to an ordinary round, and every member read (and answered) the private message.
            return if (target in members) {
                RoomTurnPlan.Turns(listOf(RoomWake(target, isLast = false, reason = WakeReason.WHISPER)))
            } else {
                RoomTurnPlan.Ack(emptyList())
            }
        }
        input.hearOut?.takeIf { it in members }?.let { dissenter ->
            // "Hear X out": X makes its case in full first; then every other member reads it and
            // answers it once (over today's budget, X alone).
            val others = if (input.capReached) {
                emptyList()
            } else {
                order(members.filter { it != dissenter }, input.recentSpeakers)
                    .map { RoomWake(it, isLast = false, reason = WakeReason.HEAR_OUT_REPLY, addressedBy = dissenter) }
            }
            return RoomTurnPlan.Turns(listOf(RoomWake(dissenter, isLast = false, reason = WakeReason.HEAR_OUT)) + others)
        }
        val routed = input.addressing != null
        val addressed = input.addressing ?: addressing(input)
        val named = addressed.named.filter { it in members }

        if (ackOnly(input)) {
            // "thanks Leoni" is a thank-you to Leonie: the heart goes to her.
            val called = (named + RoomVocative.addressed(input.text, members, input.names)).distinct()
            val asked = input.lastAgent?.takeIf { (_, text) -> text.takeLast(QUESTION_WINDOW).contains('?') }
            if (asked != null && input.replyTo == null && called.isEmpty()) {
                return RoomTurnPlan.Turns(listOf(RoomWake(asked.first, isLast = false, reason = WakeReason.REPLY)))
            }
            val hearts = when {
                input.replyTo != null -> listOf(input.replyTo)
                called.isNotEmpty() -> called
                else -> listOfNotNull(input.lastAgent?.first)
            }
            return RoomTurnPlan.Ack(hearts)
        }

        input.replyTo?.takeIf { it in members }?.let { target ->
            // A reply to one member is for that member (and anyone else he @named): the others stay
            // out. Over the daily cap only the member replied to answers.
            val others = if (input.capReached) emptyList() else named.filter { it != target }
            return RoomTurnPlan.Turns(
                listOf(RoomWake(target, isLast = false, reason = WakeReason.REPLY)) +
                    others.map { RoomWake(it, isLast = false, reason = WakeReason.MENTIONED) },
            )
        }
        // "Decide: ..." asks every member for a blind vote, like @everyone.
        if ((addressed.everyone || RoomDecide.isQuestion(input.text)) && !input.capReached) {
            return RoomTurnPlan.Turns(members.map { RoomWake(it, isLast = false, reason = WakeReason.EVERYONE, greeting = addressed.greeting) })
        }
        val voiced = members.filter { input.voiceOf(it) != RoomVoice.NAMED_ONLY }
        if (named.isNotEmpty()) {
            if (input.capReached) return RoomTurnPlan.Turns(listOf(RoomWake(named.first(), isLast = false, reason = WakeReason.MENTIONED)))
            val first = named.map { RoomWake(it, isLast = false, reason = WakeReason.MENTIONED) }
            // He @named them: only they answer.
            if (!routed) return RoomTurnPlan.Turns(first)
            // The router read whom it is for: they answer first, then the others may add theirs.
            val rest = order(voiced.filter { it !in named }, input.recentSpeakers)
                .map { RoomWake(it, isLast = false, reason = WakeReason.CHIME, addressedBy = named.first()) }
            return RoomTurnPlan.Turns(first + rest)
        }
        if (input.capReached || voiced.isEmpty()) {
            return RoomTurnPlan.Turns(listOf(RoomWake(input.hostId, isLast = false, reason = WakeReason.HOST)))
        }
        // The host answers first; a host that speaks only when named leaves it to the first member
        // who speaks unasked.
        val lead = if (input.hostId in voiced) input.hostId else voiced.first()
        val rest = order(voiced.filter { it != lead }, input.recentSpeakers)
        // A hello or goodbye to the group: each may say something back (a work room's only with
        // something to add); when nobody has, the last one does ([RoomTurnQueue.next]).
        if (addressed.greeting) {
            return RoomTurnPlan.Turns((listOf(lead) + rest).map { RoomWake(it, isLast = false, reason = WakeReason.WAVE, greeting = true) })
        }
        return RoomTurnPlan.Turns(
            listOf(RoomWake(lead, isLast = false, reason = WakeReason.HOST, othersDue = rest.isNotEmpty())) +
                rest.map { RoomWake(it, isLast = false, reason = WakeReason.CHIME, addressedBy = lead) },
        )
    }

    /**
     * Whom [input] is for by the hard rules alone: the members he @named, in order, and @everyone.
     * What [plan] reads when [WaveInput.addressing] is null; anything subtler (a name without an
     * @, the member he is still talking with, a hello to the group) is the router's to read.
     */
    fun addressing(input: WaveInput): RoomAddressing {
        val mentions = RoomMention.mentions(input.text, input.members, input.names)
        return RoomAddressing(
            named = mentions.mapNotNull { it.member }.distinct(),
            everyone = mentions.any { it.everyone },
        )
    }

    /**
     * [input] only acknowledges ("thanks!", "ok 👍", "thanks Leoni"): nobody is woken, a heart goes
     * on the reply it thanks for (unless the last member asked him something, [plan]). The names
     * he calls are left out before the check.
     */
    fun ackOnly(input: WaveInput): Boolean =
        RoomAck.isAckOnly(
            RoomVocative.withoutCalls(input.text, input.members, input.names),
            input.hasAttachments,
            input.names.values,
            input.ownerName,
        )

    /**
     * The last thing a member said in the room with words, not a whisper's answer, as
     * (speaker, text): an "ok" right after it asked something answers it.
     */
    fun lastAgent(messages: List<UIMessage>, hostId: Uuid): Pair<Uuid, String>? = messages
        .lastOrNull { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() && RoomProjection.whisperFor(it, hostId) == null }
        ?.let { (it.speakerId ?: hostId) to it.toText() }

    /** The members who wrote in [messages], the most recent first, each once (an untagged reply is the host's). */
    fun recentSpeakers(messages: List<UIMessage>, hostId: Uuid): List<Uuid> = messages.asReversed()
        .filter { it.role == MessageRole.ASSISTANT && !RoomPass.isDropped(it) }
        .map { it.speakerId ?: hostId }
        .distinct()

    /**
     * [members] in the order they take their turns: the one who spoke least recently first, one
     * who never spoke before all of them; members alike keep the room's own order.
     */
    fun order(members: List<Uuid>, recentSpeakers: List<Uuid>): List<Uuid> {
        val seen = recentSpeakers.withIndex().associate { (index, id) -> id to index }
        return members.sortedByDescending { seen[it] ?: Int.MAX_VALUE }
    }

    /**
     * What a planned turn reads: the first answers on its own; every later one has read what was
     * said before it, except in a blind round ([BLIND]).
     */
    fun kindOf(wake: RoomWake, first: Boolean): RoomMemberTurn.Kind =
        if (first || wake.reason in BLIND) RoomRoundEngine.kindFor(wake.reason) else RoomMemberTurn.Kind.HOP

    private const val QUESTION_WINDOW = 200
}

/** A turn that answered: it spoke, or said much the same as an earlier reply. */
val TurnOutcome.answered: Boolean get() = this == TurnOutcome.Spoke || this == TurnOutcome.Duplicate

/**
 * The members still to answer one owner message, taken one at a time ([next]) as each turn ends.
 * Not thread-safe: the round asks from its one loop.
 */
class RoomTurnQueue(waiting: List<RoomRoundEngine.MemberRun>) {

    private val waiting = ArrayDeque(waiting)

    /** The members still waiting, in order. */
    val remaining: List<Uuid> get() = waiting.map { it.wake.member }

    /** Nobody else answers this message. */
    fun clear() = waiting.clear()

    /**
     * The next member to answer, having read [results] (every turn of the round so far, in order),
     * or null when nobody is left or the round must not go on:
     *
     *  - the last member was stopped or waits on his OK: nobody else speaks now;
     *  - "Hear X out" and X could not make its case: the others would answer a case never made;
     *  - the newest reply asked a member who is still waiting to take its own turn ([asked]): that
     *    member answers next, as asked (a hand-off that costs no extra turn);
     *  - a member taking its own turn while nobody has answered him yet (the first stayed quiet,
     *    reacted or failed) answers first instead, as the host would;
     *  - otherwise the next one, having read the first answer ([RoomWake.addressedBy] its author),
     *    and "Hear X out", X's case.
     *
     * [hopsLeft]: the hand-offs still allowed for this message, for the cue of an asked member.
     */
    fun next(results: List<MemberTurnResult>, asked: HopDetection.Hop? = null, hopsLeft: Int = 0): RoomRoundEngine.MemberRun? {
        val last = results.lastOrNull()
        if (last != null && (last.outcome == TurnOutcome.Stopped || last.outcome == TurnOutcome.Parked)) {
            waiting.clear()
            return null
        }
        if (results.any { it.wake.reason == WakeReason.HEAR_OUT && !it.outcome.answered }) {
            waiting.clear()
            return null
        }
        // Never ahead of a member he named or replied to himself.
        val heAddressedWaiting = waiting.any { it.wake.reason == WakeReason.MENTIONED || it.wake.reason == WakeReason.REPLY }
        val askedAt = asked?.takeIf { !heAddressedWaiting }?.let { hop -> waiting.indexOfFirst { it.wake.member == hop.target && it.wake.reason == WakeReason.CHIME } } ?: -1
        if (asked != null && last != null && askedAt >= 0) {
            val run = waiting.removeAt(askedAt)
            return run.copy(
                wake = RoomWake(run.wake.member, isLast = false, reason = WakeReason.ADDRESSED, addressedBy = last.member),
                kind = RoomMemberTurn.Kind.HOP,
                hopSource = last.messageId,
                request = asked.sentence,
                hopsLeft = hopsLeft,
            )
        }
        val run = waiting.removeFirstOrNull() ?: return null
        val wake = run.wake
        return when (wake.reason) {
            WakeReason.CHIME -> {
                val lead = results.firstOrNull { it.outcome.answered }
                if (lead == null) {
                    // Nobody has answered him yet: this member answers first.
                    run.copy(
                        wake = RoomWake(wake.member, isLast = false, reason = WakeReason.HOST, othersDue = waiting.isNotEmpty()),
                        kind = RoomRoundEngine.kindFor(WakeReason.HOST),
                    )
                } else {
                    // A quick agreement lands on the first answer, which it has read.
                    run.copy(wake = wake.copy(addressedBy = lead.member), hopSource = lead.messageId)
                }
            }
            // A hello nobody has answered yet: the last one answers him, as the host would.
            WakeReason.WAVE -> if (waiting.isEmpty() && results.none { it.outcome.answered }) {
                run.copy(
                    wake = RoomWake(wake.member, isLast = false, reason = WakeReason.HOST, greeting = wake.greeting),
                    kind = RoomRoundEngine.kindFor(WakeReason.HOST),
                )
            } else {
                run
            }
            // A 👍 on X's case lands on it.
            WakeReason.HEAR_OUT_REPLY -> run.copy(
                hopSource = results.lastOrNull { it.member == wake.addressedBy && it.outcome.answered }?.messageId,
            )
            else -> run
        }
    }
}

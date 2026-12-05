package me.rerere.rikkahub.room

import kotlin.uuid.Uuid

/** What an owner message sets off in a room. */
sealed interface WavePlan {
    /**
     * These members answer (in parallel when there are several). Lead first, [wakes] is the lead
     * alone and [chimes] answer after reading it.
     */
    data class Wake(
        val wakes: List<RoomWake>,
        /**
         * Lead first: who answers once the lead's answer is final, having read it. A member named
         * too answers ([WakeReason.MENTIONED]); the others may chime in ([WakeReason.CHIME]): one
         * call reads the answer and gives each an emoji, a line to add, or nothing
         * ([RoomSelector.afterLead]). Each has the planned lead as [RoomWake.addressedBy].
         */
        val chimes: List<RoomWake> = emptyList(),
    ) : WavePlan

    /** Only an acknowledgement: nobody answers; a heart goes on these members' last messages. */
    data class Ack(val heartFor: List<Uuid>) : WavePlan
}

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
    /** The last agent message before this one, for "ok" answering a question. */
    val lastAgent: Pair<Uuid, String>? = null,
    /** The member he was just talking to ([RoomFollowUp.target]): a message to nobody in particular goes on with her. */
    val followUp: Uuid? = null,
    /**
     * The room's [RoomConfig.leadFirst]: one member answers first and the others read it. Off
     * here by default, so a caller that does not pass the room's setting gets the blind wave.
     */
    val leadFirst: Boolean = false,
    /**
     * A chat room ([RoomKind.SOCIAL]): a hello or goodbye to the group ([RoomAck.isGreeting]) is
     * answered by everyone, PASS never offered, and never taken as a follow-up to one member.
     */
    val social: Boolean = false,
)

/**
 * Who will answer, as the To-line shows it while the owner types: the same plan the round runs.
 */
data class PlannedAudience(
    /** Everyone the message wakes, the lead first. Empty: nobody answers (an acknowledgement). */
    val answer: List<Uuid> = emptyList(),
    /** Lead first: the member who answers first; null when everyone answers at once or one answers alone. */
    val lead: Uuid? = null,
    /** Of [answer], those who read the lead and may add, react or stay quiet. */
    val mayChimeIn: List<Uuid> = emptyList(),
    /** Everyone answers at once without reading each other (@everyone, "Decide:", the setting off). */
    val blind: Boolean = false,
    /** The room's quick pick will choose which of [answer] actually speak. */
    val pickMayNarrow: Boolean = false,
)

/**
 * Who answers an owner message in a room where everyone answers at once:
 *
 *  1. a whisper -> that member alone; "Hear X out" -> X, then each other member, having read X;
 *  2. only an acknowledgement -> nobody (a heart), unless the last agent asked a question;
 *  3. a reply to one member's message -> that member (plus anyone @named);
 *  4. @everyone (or "you guys") -> everyone, nobody passes; @names or called names -> those members;
 *  5. a follow-up to the member he was just talking to -> that member ([RoomFollowUp]);
 *  6. today's budget used up -> the host alone;
 *  7. otherwise every member whose voice is not "only when named", briefly, or passing.
 *
 * A background worker's result never reaches the planner: the round sends it back to the member
 * that dispatched it (ChatRoomParallel).
 *
 * Lead first (the room's default), 3, 4's @names and 7 become one lead (the member replied to,
 * the first named, else the host) whose answer the others read before they speak: members named
 * too answer, every other voiced member may chime in. @everyone and "Decide:" stay blind: there
 * independent answers are the point.
 */
object RoomWavePlanner {

    fun plan(input: WaveInput): WavePlan {
        val members = input.members
        input.whisperTo?.let { target ->
            // A whisper to a member who has left is answered by nobody: it used to fall through
            // to an ordinary wave, and every member read (and answered) the private message.
            return if (target in members) {
                WavePlan.Wake(listOf(RoomWake(target, isLast = false, reason = WakeReason.WHISPER)))
            } else {
                WavePlan.Ack(emptyList())
            }
        }
        input.hearOut?.takeIf { it in members }?.let { dissenter ->
            // "Hear X out": X makes its case in full first, whatever the room's answering style;
            // then every other member reads it and answers it once (over today's budget, X alone).
            val others = if (input.capReached) {
                emptyList()
            } else {
                members.filter { it != dissenter }
                    .map { RoomWake(it, isLast = false, reason = WakeReason.HEAR_OUT_REPLY, addressedBy = dissenter) }
            }
            return WavePlan.Wake(listOf(RoomWake(dissenter, isLast = false, reason = WakeReason.HEAR_OUT)), chimes = others)
        }
        val mentions = RoomMention.mentions(input.text, members, input.names)
        // "@Leonie", and also "Leoni?" / "hey Leonie": a name he calls without the @ asks that member too.
        val named = (mentions.mapNotNull { it.member } + RoomVocative.addressed(input.text, members, input.names)).distinct()
        // "you guys", "both of you", "good night everyone": the whole group, like @everyone.
        val everyone = mentions.any { it.everyone } || RoomVocative.toEveryone(input.text)
        // "thanks Leoni" is a thank-you to Leonie: the name goes before the check, the heart to her.
        val said = RoomVocative.withoutCalls(input.text, members, input.names)

        if (RoomAck.isAckOnly(said, input.hasAttachments, input.names.values, input.ownerName)) {
            val asked = input.lastAgent?.takeIf { (_, text) -> text.takeLast(QUESTION_WINDOW).contains('?') }
            if (asked != null && input.replyTo == null && named.isEmpty()) {
                return WavePlan.Wake(listOf(RoomWake(asked.first, isLast = false, reason = WakeReason.REPLY)))
            }
            val hearts = when {
                input.replyTo != null -> listOf(input.replyTo)
                named.isNotEmpty() -> named
                else -> listOfNotNull(input.lastAgent?.first)
            }
            return WavePlan.Ack(hearts)
        }

        val voiced = members.filter { input.voiceOf(it) != RoomVoice.NAMED_ONLY }
        val leadFirst = input.leadFirst && !input.capReached
        // N4: "hey", "good night": in a chat room everyone says something back.
        val greets = input.social && RoomAck.isGreeting(said)

        input.replyTo?.takeIf { it in members }?.let { target ->
            // Over the daily cap only the member replied to answers.
            val others = if (input.capReached) emptyList() else named.filter { it != target }
            val lead = RoomWake(target, isLast = false, reason = WakeReason.REPLY)
            // A reply to one member is for that member (and anyone else he named): no unasked chime-ins.
            if (leadFirst) return WavePlan.Wake(listOf(lead), chimes = after(target, others, emptyList()))
            return WavePlan.Wake(listOf(lead) + others.map { RoomWake(it, isLast = false, reason = WakeReason.MENTIONED) })
        }
        // M7e - "Decide: ..." asks every member for a blind vote, like @everyone.
        if ((everyone || RoomDecide.isQuestion(input.text)) && !input.capReached) {
            return WavePlan.Wake(members.map { RoomWake(it, isLast = false, reason = WakeReason.EVERYONE, greeting = greets) })
        }
        if (named.isNotEmpty()) {
            val chosen = if (input.capReached) named.take(1) else named
            if (leadFirst) {
                val lead = chosen.first()
                return WavePlan.Wake(
                    listOf(RoomWake(lead, isLast = false, reason = WakeReason.MENTIONED)),
                    // Naming someone asks them: the others stay quiet unless named too.
                    chimes = after(lead, chosen.drop(1), emptyList()),
                )
            }
            return WavePlan.Wake(chosen.map { RoomWake(it, isLast = false, reason = WakeReason.MENTIONED) })
        }
        input.followUp?.takeIf { it in voiced && !greets }?.let { target ->
            // A follow-up to whoever he was just talking to: like a reply to her, hers alone.
            return WavePlan.Wake(listOf(RoomWake(target, isLast = false, reason = WakeReason.REPLY)))
        }
        if (input.capReached) {
            return WavePlan.Wake(listOf(RoomWake(input.hostId, isLast = false, reason = WakeReason.HOST)))
        }
        if (voiced.isEmpty()) return WavePlan.Wake(listOf(RoomWake(input.hostId, isLast = false, reason = WakeReason.HOST)))
        // A hello or goodbye in a chat room: everyone at once, the way people say hi back at the same
        // time, nobody waiting for the host's whole reply (the stagger spaces them on screen).
        if (greets) return WavePlan.Wake(voiced.map { RoomWake(it, isLast = false, reason = WakeReason.WAVE, greeting = true) })
        if (leadFirst) {
            // The host leads; a host that speaks only when named leaves it to the first member who
            // speaks unasked, at once (nothing waits for a pick).
            val lead = if (input.hostId in voiced) input.hostId else voiced.first()
            val chimes = after(lead, emptyList(), voiced)
            // Only with someone due after it may the host leave a message to the member it is for.
            return WavePlan.Wake(
                listOf(RoomWake(lead, isLast = false, reason = WakeReason.HOST, othersDue = chimes.isNotEmpty())),
                chimes = chimes,
            )
        }
        return WavePlan.Wake(voiced.map { RoomWake(it, isLast = false, reason = WakeReason.WAVE) })
    }

    /** After [lead]: the other named members answer, then every other voiced member may chime in. */
    private fun after(lead: Uuid, alsoNamed: List<Uuid>, voiced: List<Uuid>): List<RoomWake> {
        val answering = alsoNamed.filter { it != lead }
        return answering.map { RoomWake(it, isLast = false, reason = WakeReason.MENTIONED, addressedBy = lead) } +
            voiced.filter { it != lead && it !in answering }
                .map { RoomWake(it, isLast = false, reason = WakeReason.CHIME, addressedBy = lead) }
    }

    /**
     * The members the room's quick pick ([RoomSelector]) may narrow down for [plan], or empty
     * when it needs no pick: only a message to nobody in particular that wakes
     * [RoomSelector.MIN_WAVE] or more members at once. Lead first never picks: the lead starts at
     * once, and one call after its answer decides the chime-ins ([RoomSelector.afterLead]). A chat
     * room's hello is never narrowed: everyone says hi back.
     */
    fun pickCandidates(plan: WavePlan.Wake): List<Uuid> =
        if (plan.chimes.isEmpty() && plan.wakes.none { it.greeting } && RoomSelector.worthPicking(plan.wakes)) {
            plan.wakes.map { it.member }
        } else {
            emptyList()
        }

    /** Who [input] would wake if sent now ([plan] without running anything); for the To-line. */
    fun audience(input: WaveInput, smartPick: Boolean): PlannedAudience = when (val plan = plan(input)) {
        is WavePlan.Ack -> PlannedAudience()
        is WavePlan.Wake -> PlannedAudience(
            answer = (plan.wakes + plan.chimes).map { it.member }.distinct(),
            lead = plan.wakes.singleOrNull()?.member?.takeIf { plan.chimes.isNotEmpty() },
            mayChimeIn = plan.chimes.filter { it.reason == WakeReason.CHIME }.map { it.member },
            blind = plan.chimes.isEmpty() && plan.wakes.size > 1,
            pickMayNarrow = smartPick && pickCandidates(plan).isNotEmpty(),
        )
    }

    private const val QUESTION_WINDOW = 200
}

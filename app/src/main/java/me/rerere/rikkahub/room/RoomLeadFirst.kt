package me.rerere.rikkahub.room

import kotlin.uuid.Uuid

/**
 * Lead first, after a lead's turn: who goes next. Pure, so the whole hand-over is testable.
 *
 *  - the lead answered (or its reply folded into an earlier one): the members it reads for go now,
 *    all at once: those he named, and a chime-in only with a line to add from the one call that
 *    read the answer ([RoomSelector.afterLead]; without that call, every chime-in). Their replies
 *    still appear one at a time ([RoomRevealQueue]);
 *  - the lead failed, passed (a "PASS: note" too) or only reacted: the next member waiting leads
 *    instead, so one broken model or a host leaving the message to the member it was for never
 *    silences the members he named or who are due to speak (not for "Hear X out": only X can make
 *    its case);
 *  - the lead was stopped or waits on an approval: nobody else speaks;
 *  - once the chime-ins are done, a push back on screen gets the lead's one comeback ([comeback]).
 */
object RoomLeadFirst {

    sealed interface Next {
        /** These runs read [lead]'s answer and go now. */
        data class Chime(val lead: Uuid, val runs: List<RoomRoundEngine.MemberRun>) : Next

        /** The lead failed: [run] leads instead; [rest] wait for its answer. */
        data class NewLead(val run: RoomRoundEngine.MemberRun, val rest: List<RoomWake>) : Next

        data object Done : Next
    }

    /**
     * @param lead the member that just led.
     * @param result its turn's result; null = it never ran.
     * @param waiting the members planned after it, in order ([WavePlan.Wake.chimes]).
     * @param lines the line each chime-in would add, from the call that read the lead's answer:
     *   a chime-in without one sits this out, one with one carries it as its intent. Null = no such
     *   call (no fast model, or the room's setting off): every chime-in reads the answer. A member
     *   named by the owner always answers.
     * @param pushBacks of [lines], the members whose line pushed back on the lead (the rest add).
     */
    fun after(
        lead: Uuid,
        result: MemberTurnResult?,
        waiting: List<RoomWake>,
        lines: Map<Uuid, String>?,
        pushBacks: Set<Uuid> = emptySet(),
    ): Next {
        val left = chosen(waiting, lines).filter { it.member != lead }
        if (left.isEmpty() || result == null) return Next.Done
        return when (result.outcome) {
            TurnOutcome.Spoke, TurnOutcome.Duplicate -> Next.Chime(
                lead = lead,
                runs = left.map { wake ->
                    val line = lines?.get(wake.member)?.takeIf { wake.reason == WakeReason.CHIME }
                    RoomRoundEngine.MemberRun(
                        wake = wake.copy(addressedBy = lead),
                        // It reads the round so far, the lead's answer included.
                        kind = RoomMemberTurn.Kind.HOP,
                        // Where an agreeing chime-in's reaction lands: the lead's answer.
                        hopSource = result.messageId,
                        note = line,
                        stance = line?.let { if (wake.member in pushBacks) RoomDissent.PUSH_BACK else RoomDissent.ADD },
                    )
                },
            )
            // "Hear X out": nobody can make X's case for it, and the others would answer a case
            // never made.
            is TurnOutcome.Failed, is TurnOutcome.RaisedHand, TurnOutcome.Passed, TurnOutcome.Reacted -> if (result.wake.reason == WakeReason.HEAR_OUT) {
                Next.Done
            } else {
                val heir = left.first()
                val rest = left.drop(1)
                val reason = if (heir.reason == WakeReason.MENTIONED) WakeReason.MENTIONED else WakeReason.HOST
                // A chime-in that leads may leave it on only while someone is still due after it.
                val othersDue = reason == WakeReason.HOST && rest.isNotEmpty()
                Next.NewLead(
                    run = RoomRoundEngine.MemberRun(wake = RoomWake(heir.member, isLast = false, reason = reason, othersDue = othersDue)),
                    rest = rest,
                )
            }
            else -> Next.Done
        }
    }

    /**
     * Whether the call after the lead decides who of [waiting] chimes in: the lead answered and a
     * chime-in waits for it ([reads]: the room's "Pick who answers" is on and the round may read).
     */
    fun readsAfter(reads: Boolean, result: MemberTurnResult?, waiting: List<RoomWake>, lead: Uuid): Boolean =
        reads && (result?.outcome == TurnOutcome.Spoke || result?.outcome == TurnOutcome.Duplicate) &&
            waiting.any { it.reason == WakeReason.CHIME && it.member != lead }

    /** Of [waiting], the members he named: they go at once and never wait on the call after the lead. */
    fun beforeRead(waiting: List<RoomWake>): List<RoomWake> = waiting.filter { it.reason != WakeReason.CHIME }

    /**
     * A chime-in that was given a line ([note]) and then said nothing (PASS, empty): its line waits
     * as a raised hand he can tap, instead of a "Thinking" row that just goes. Any other silence is
     * a pass.
     */
    fun silence(wake: RoomWake, note: String?): TurnOutcome =
        note?.takeIf { wake.reason == WakeReason.CHIME && it.isNotBlank() }?.let { TurnOutcome.RaisedHand(RoomPass.gist(it)) }
            ?: TurnOutcome.Passed

    /** [waiting] narrowed by [lines]: named members stay, chime-ins only with a line. */
    fun chosen(waiting: List<RoomWake>, lines: Map<Uuid, String>?): List<RoomWake> =
        if (lines == null) waiting else waiting.filter { it.reason != WakeReason.CHIME || it.member in lines }

    /**
     * One real exchange in the open (B3): once the chime-ins are done, [lead] answers one push back,
     * once. The first chime-in on screen whose line pushed back ([pushBacks], from the call after
     * the lead) and that showed as words gets [lead]'s one short turn, addressed to it by name (a
     * reply, or a 👍 on it). Null when none did, or when [used]: at most one comeback per owner
     * message, across all members, and nobody replies to it.
     */
    fun comeback(lead: Uuid, pushBacks: Set<Uuid>, results: List<MemberTurnResult>, used: Boolean): RoomRoundEngine.MemberRun? {
        if (used) return null
        val target = results
            .filter { result ->
                result.member != lead && result.member in pushBacks && result.wake.reason == WakeReason.CHIME &&
                    result.outcome == TurnOutcome.Spoke && result.messageId != null
            }
            .minByOrNull { it.firstVisibleAtMs ?: Long.MAX_VALUE }
            ?: return null
        return RoomRoundEngine.MemberRun(
            wake = RoomWake(lead, isLast = false, reason = WakeReason.COMEBACK, addressedBy = target.member),
            // It reads the round, the push back included.
            kind = RoomMemberTurn.Kind.HOP,
            // Where its 👍 lands: the push back.
            hopSource = target.messageId,
            note = RoomPass.gist(target.text).takeIf { it.isNotBlank() },
        )
    }

    /**
     * What a finished reply hands on in a lead-first round: the comeback hands nothing on (it ends
     * the exchange), and a push back never also asks [lead] with @Name (the comeback is its one
     * answer, or it was used already). "Hear X out" hands nothing on either: X's case and the
     * others' one answer each are the whole exchange. Anything else as [detected].
     * [social]: a chat room, where a comeback is just talk and may ask someone (the room's free
     * member-to-member turns, [RoomConfig.SOCIAL_HOPS], are the limit).
     */
    fun handsOn(
        result: MemberTurnResult,
        detected: HopDetection,
        lead: Uuid?,
        pushBacks: Set<Uuid>,
        social: Boolean = false,
    ): HopDetection = when {
        social && result.wake.reason == WakeReason.COMEBACK -> detected
        result.wake.reason in ENDS_EXCHANGE -> HopDetection.None
        detected is HopDetection.Hop && result.wake.reason == WakeReason.CHIME && result.member in pushBacks &&
            detected.target == lead -> HopDetection.None
        else -> detected
    }

    private val ENDS_EXCHANGE = setOf(WakeReason.COMEBACK, WakeReason.HEAR_OUT, WakeReason.HEAR_OUT_REPLY)
}

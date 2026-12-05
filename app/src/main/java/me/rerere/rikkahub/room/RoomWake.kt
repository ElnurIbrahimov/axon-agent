package me.rerere.rikkahub.room

import kotlin.uuid.Uuid

/**
 * audit/rooms P3 - one planned turn of a room round.
 *
 * A wake is a *plan*, not a result: the member may still pass. Silence is recorded by
 * [RoomPass] and stays visible in the transcript, which is the whole point of scheduling
 * explicitly instead of letting every participant answer by default.
 */
data class RoomWake(
    val member: Uuid,
    /**
     * True for the last wake the round is allowed to run. The prompt then carries a
     * "reply only if essential" cue - the anti-drift mechanism for open-floor rooms, where
     * three agents would otherwise keep handing the topic back and forth.
     */
    val isLast: Boolean,
    val reason: WakeReason,
    /**
     * The member whose own turn named this one, for [WakeReason.INVITED]
     * and [WakeReason.ADDRESSED]. The cue can then say who asked, which is the difference between
     * "someone wants me" and "Rex wants me". For [WakeReason.CHIME]: the lead whose answer this
     * member read ("Rex answered above").
     */
    val addressedBy: Uuid? = null,
    /**
     * [WakeReason.HOST] only: other members are due to speak after it this round, so it may answer
     * PASS and leave a message meant for one of them to them. False wherever the host answers
     * alone (over the daily cap, every other member only when named, a room taking turns): there
     * its cue never offers PASS.
     */
    val othersDue: Boolean = false,
    /** [WakeReason.HOST] only: its second try after it answered PASS with nobody else to answer ([RoomPass.answerAlone]). */
    val passedAlone: Boolean = false,
    /**
     * N4, a chat room: he said hello or goodbye to the group ([RoomAck.isGreeting]). Everyone says
     * something back, so the cue never offers PASS.
     */
    val greeting: Boolean = false,
) {
    companion object {
        /**
         * The wake to reuse when a member's turn is regenerated.
         *
         * The first run of the turn carried a cue ("the user addressed this turn to you by
         * name"), and a regenerate that drops it re-runs the same member under different
         * instructions - so the second answer is not the first answer retried, it is a different
         * question. The reason its message [recorded] (`RoomTurn.reason`) is the one used, so a
         * member he named or replied to stays one and answers in full ([RoomReplyLength]). Not a
         * reason that may PASS (a chime-in, a hand-off, a wave...): the regenerate path never
         * reads a PASS or a REACT, so its cue could post a literal "PASS". That one, and a message
         * that recorded none (an older one), is derived from the mode and the previous speaker,
         * the planner's own inputs, and a derived role that may PASS (a take-turns hand-off, the
         * open floor) answers as one he named. `isLast` is false because a regenerate is not the
         * round's last wake (asking for brevity would change the answer as well).
         */
        fun forRegenerate(
            speaker: Uuid,
            host: Uuid,
            mode: RoomMode,
            previousSpeaker: Uuid?,
            recorded: String? = null,
        ): RoomWake {
            val derived = when {
                speaker == host -> WakeReason.HOST
                mode == RoomMode.HOST_INVITES && previousSpeaker == host -> WakeReason.INVITED
                mode == RoomMode.MENTION -> WakeReason.MENTIONED
                else -> WakeReason.OPEN_FLOOR
            }
            val reason = wakeReasonOf(recorded)?.takeIf { !it.offersPass }
                ?: derived.takeIf { !it.offersPass }
                ?: WakeReason.MENTIONED
            return RoomWake(member = speaker, isLast = false, reason = reason)
        }
    }
}

enum class WakeReason {
    /** The room's host, answering by default (no mention, or the host-invites first turn). */
    HOST,

    /** Named by the user in this turn's message. */
    MENTIONED,

    /** Woken only because the room is `open_floor`; the most likely member to pass. */
    OPEN_FLOOR,

    /** Named by the host in its own reply (`host_invites` only). */
    INVITED,

    /**
     * Named by a PEER in that peer's own turn. Before this, the only
     * hand-off the scheduler could act on was the host's, and only in one mode: two members could
     * discuss each other by name all day and the room would never pass the point on.
     */
    ADDRESSED,

    /**
     * The second round, woken because the board says this member owns
     * work that is still open (or because the host has to decide on parked work). Never more than
     * one per user message; see [RoomScheduler.planContinuation].
     */
    CONTINUED,

    /** A panel stance: answer the user's question on your own. */
    PANEL_STANCE,

    /** The host closing a panel: reconcile the stances into one reply. */
    PANEL_SYNTHESIS,

    /** Nobody was named: every member answers at once, independently, briefly, or passes. */
    WAVE,

    /** The owner wrote @everyone: every member answers, nobody passes. */
    EVERYONE,

    /** The owner replied to this member's message. */
    REPLY,

    /** The owner tapped this member's raised hand: say the different take it held back. */
    RAISED_HAND,

    /** The owner whispered to this member: only it sees the message, and its answer is private too. */
    WHISPER,

    /** The morning standup: each member says what is on its plate for the owner today. */
    STANDUP,

    /** The react round: after a blind wave, a member reads the others' answers and reacts once. */
    REACT,

    /**
     * Lead first: the lead answered, and this member has read it. It adds only what is new,
     * disagrees with a reason, reacts, or passes. [RoomWake.addressedBy] is the lead.
     */
    CHIME,

    /**
     * Lead first: a chime-in pushed back on the lead, and the lead answers it once, by name, or
     * with a 👍 on it ([RoomLeadFirst.comeback]). [RoomWake.addressedBy] is the member who pushed
     * back. At most one per owner message, and nobody replies to it.
     */
    COMEBACK,

    /**
     * "Hear X out": the owner asked to hear the round's lone dissenter out. It makes its case in
     * full, first; then each other member answers it ([HEAR_OUT_REPLY]).
     */
    HEAR_OUT,

    /**
     * "Hear X out": having read X's case, this member answers it once, in a line or with a 👍 on
     * it. [RoomWake.addressedBy] is X. Nobody hands on from it.
     */
    HEAR_OUT_REPLY,

    /** Team task: the lead plans it. */
    TASK_PLAN,

    /** Team task: a worker does its item. */
    TASK_WORK,

    /** Team task: the lead checks the board. */
    TASK_CHECK,

    /** Team task: a colleague reviews the work. */
    TASK_REVIEW,

    /** Team task: the lead writes the answer. */
    TASK_FINAL,
}

/**
 * The wake reason a message recorded ([wire]); null for none or one that is not a wake (a
 * "duplicate"). A hand-off reads as [WakeReason.INVITED] (it shares its wire with ADDRESSED).
 */
fun wakeReasonOf(wire: String?): WakeReason? = wire?.let { w -> WakeReason.entries.firstOrNull { it.wire == w } }

/** How a wake reason is recorded on the message ([me.rerere.ai.ui.UIMessageAnnotation.RoomTurn]). */
val WakeReason.wire: String
    get() = when (this) {
        WakeReason.HOST -> "host"
        WakeReason.MENTIONED -> "named"
        WakeReason.OPEN_FLOOR -> "open_floor"
        WakeReason.INVITED, WakeReason.ADDRESSED -> "handoff"
        WakeReason.CONTINUED -> "continued"
        WakeReason.PANEL_STANCE -> "panel"
        WakeReason.PANEL_SYNTHESIS -> "summary"
        WakeReason.WAVE -> "wave"
        WakeReason.EVERYONE -> "everyone"
        WakeReason.REPLY -> "reply"
        WakeReason.RAISED_HAND -> "raised_hand"
        WakeReason.WHISPER -> RoomProjection.WHISPER_REASON
        WakeReason.STANDUP -> "standup"
        WakeReason.REACT -> "react"
        WakeReason.CHIME -> "chime"
        WakeReason.COMEBACK -> "comeback"
        WakeReason.HEAR_OUT -> RoomProjection.HEAR_OUT_REASON
        WakeReason.HEAR_OUT_REPLY -> "hear_out_reply"
        WakeReason.TASK_PLAN -> "task_plan"
        WakeReason.TASK_WORK -> "task_work"
        WakeReason.TASK_CHECK -> "task_check"
        WakeReason.TASK_REVIEW -> "task_review"
        WakeReason.TASK_FINAL -> "task_final"
    }

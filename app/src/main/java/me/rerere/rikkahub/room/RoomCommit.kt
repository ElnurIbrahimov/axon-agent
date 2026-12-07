package me.rerere.rikkahub.room

import kotlin.uuid.Uuid

/** A reply already finished in this round (for duplicate checks and reaction targets). */
data class CommittedReply(val member: Uuid, val messageId: Uuid, val text: String)

/** What happens to a member's finished turn. */
sealed interface CommitDecision {
    /** An answer: it stays (it is already on screen if it was long). */
    data object Post : CommitDecision

    /** Nothing to add: no message. */
    data object Silent : CommitDecision

    /** An emoji on another message instead of a reply. [targetId] null = the round's anchor. */
    data class React(val targetId: Uuid?, val emoji: String, val kind: String) : CommitDecision

    /** Says what [targetId] already said: folds under it as "agrees". */
    data class Duplicate(val targetId: Uuid) : CommitDecision
}

/**
 * Decides a finished room turn: a [ROOM_PASS_TOOL] call or the PASS word first, then a reaction,
 * then a near-copy of an earlier reply in the same round. A turn that used other tools always
 * posts (it did work).
 */
object RoomCommit {

    private val REACT = Regex("^(?i:react)\\s*:?\\s*(?:@(\\S+)\\s+)?(\\S+)(?:\\s+(?:to\\s+)?@(\\S+))?\\s*$")

    private val CHAT_WAKES = setOf(
        WakeReason.WAVE, WakeReason.EVERYONE, WakeReason.MENTIONED, WakeReason.REPLY, WakeReason.HOST,
        WakeReason.ADDRESSED, WakeReason.INVITED, WakeReason.OPEN_FLOOR, WakeReason.RAISED_HAND,
        // The older react round: "REACT 👍" or "agreed" is a reaction, never a bubble.
        WakeReason.REACT,
    )

    /** Where an unnamed reaction lands: the message the turn answers (the answer it read, a hand-off's source). */
    private val REACTS_ON_SOURCE = setOf(WakeReason.ADDRESSED, WakeReason.INVITED, WakeReason.REACT)
    private val DUPLICATE_WAKES = setOf(WakeReason.WAVE, WakeReason.EVERYONE, WakeReason.ADDRESSED, WakeReason.INVITED)

    /**
     * How a turn is judged: a member taking its own turn like a hand-off from the first answer it
     * read, and an answer to a dissenter's case like a hand-off from the dissenter (it may stay
     * quiet; "agreed" or a 👍 is a reaction on the message it answers). An older comeback reads
     * the same.
     */
    fun judged(wake: RoomWake): RoomWake =
        if (wake.reason in JUDGED_AS_HANDOFF) wake.copy(reason = WakeReason.ADDRESSED) else wake

    private val JUDGED_AS_HANDOFF = setOf(WakeReason.CHIME, WakeReason.COMEBACK, WakeReason.HEAR_OUT_REPLY)

    fun decide(
        text: String,
        usedTools: Boolean,
        wake: RoomWake,
        selfName: String,
        names: Map<Uuid, String>,
        committed: List<CommittedReply>,
        /** The message a hand-off came from (HOP reactions land there). */
        hopSource: Uuid? = null,
        /** Several members were named at once (their answers are compared like a wave). */
        multiAddressed: Boolean = false,
        /** False for a push back: folded as a near-copy, a disagreement would read "Rex agrees". */
        mayFold: Boolean = true,
        /**
         * N4, a chat room: a short agreement ("yes!", "same", "exactly") posts as words, as its rules
         * say agreeing can be a message. A bare emoji or an explicit REACT is still a reaction.
         */
        keepsAgreement: Boolean = false,
        /**
         * The turn's [ROOM_PASS_TOOL] call ([RoomPass.call]). Honoured on any wake, like an
         * uppercase PASS: silence, or its emoji as a reaction where a reaction can land.
         */
        passCall: RoomPass.Call? = null,
    ): CommitDecision {
        if (usedTools) return CommitDecision.Post
        passCall?.let { call -> return passed(call, wake, hopSource) }
        // "PASS: <line>" is a plain pass too: nothing waits as a raised hand any more.
        if (RoomPass.isSilence(text, selfName, wake.passOffered)) return CommitDecision.Silent
        val body = text.trim()
        if (wake.reason in CHAT_WAKES) {
            reaction(body, wake, names, committed, hopSource, keepsAgreement)?.let { return it }
        }
        if (mayFold && (wake.reason in DUPLICATE_WAKES || multiAddressed)) {
            val strip = names.values + selfName
            committed.firstOrNull { it.member != wake.member && RoomSimilarity.folds(body, it.text, strip) }
                ?.let { return CommitDecision.Duplicate(it.messageId) }
        }
        return CommitDecision.Post
    }

    private fun reaction(
        body: String,
        wake: RoomWake,
        names: Map<Uuid, String>,
        committed: List<CommittedReply>,
        hopSource: Uuid?,
        keepsAgreement: Boolean = false,
    ): CommitDecision.React? {
        val defaultTarget = if (wake.reason in REACTS_ON_SOURCE) hopSource else null
        REACT.matchEntire(body)?.let { match ->
            val emoji = EmojiText.onlyEmoji(match.groupValues[2], max = 1)?.single() ?: return null
            val named = match.groupValues[1].ifBlank { match.groupValues[3] }
            val target = named.takeIf { it.isNotBlank() }?.let { name -> latestBy(name, names, committed) } ?: defaultTarget
            return CommitDecision.React(target, emoji, "react")
        }
        // A bare emoji or "Yes!" becomes a reaction only on a turn that may stay quiet: from
        // someone he asked (the host, a member named or replied to, @everyone) it is the answer,
        // and a host's 👍 used to end the round.
        if (!wake.reason.offersPass) return null
        EmojiText.onlyEmoji(body)?.let { clusters -> return CommitDecision.React(defaultTarget, clusters.first(), "react") }
        if (!keepsAgreement && RoomHop.isAgreeOnly(body)) return CommitDecision.React(defaultTarget, AGREE_EMOJI, "agree")
        return null
    }

    /**
     * A [ROOM_PASS_TOOL] call: its emoji lands where an unnamed reaction does (the message the turn
     * answers, else the round's anchor) on a wake that may react; anywhere else, and without an
     * emoji, the member simply stays quiet.
     */
    private fun passed(call: RoomPass.Call, wake: RoomWake, hopSource: Uuid?): CommitDecision {
        // The host answering alone: an emoji would be all he gets. It is asked once more first.
        if (RoomPass.answerAlone(wake) != null) return CommitDecision.Silent
        val emoji = call.emoji ?: return CommitDecision.Silent
        if (wake.reason !in CHAT_WAKES) return CommitDecision.Silent
        val target = if (wake.reason in REACTS_ON_SOURCE) hopSource else null
        return CommitDecision.React(target, emoji, "react")
    }

    private fun latestBy(name: String, names: Map<Uuid, String>, committed: List<CommittedReply>): Uuid? {
        val member = names.entries.firstOrNull { it.value.equals(name.trimEnd(',', '.', ':'), ignoreCase = true) }?.key
            ?: return null
        return committed.lastOrNull { it.member == member }?.messageId
    }

    const val AGREE_EMOJI = "👍"
}

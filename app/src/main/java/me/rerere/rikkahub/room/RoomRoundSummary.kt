package me.rerere.rikkahub.room

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import kotlin.uuid.Uuid

/** A chip under the closing line; HEAR_OUT is "Hear X out" for the round's lone dissenter. */
enum class RoomClosingChip { SUM_UP, DECIDE, HEAR_OUT }

/**
 * How the room's last round ended, for the one quiet line under it once it settles: "Settled ·
 * Rex and Axon agree · 38s", up to three chips, and each member's time and cost on a long-press.
 * Read from the round's record ([RoomRoundRecord]) and the transcript, so it reads the same after
 * a reload. No counts and no cost on the line itself: what the room spends is in the Budget tab.
 */
data class RoomRoundSummary(
    val anchorId: Uuid,
    /** Members who agreed, then the one they agreed with; empty when nobody agreed. */
    val agreeing: List<Uuid>,
    /** The members whose replies show, in order. */
    val answered: List<Uuid>,
    /** How long the room worked on the message; null when it was not recorded. */
    val seconds: Long?,
    val receipts: List<RoomMemberReceipt>,
    /** "Sum up" can run: two or more voices, and no summary yet. */
    val canSumUp: Boolean,
    /** The split check found them backing different options. */
    val split: Boolean,
    /** The message was a blind vote already ("Decide: …"). */
    val wasVote: Boolean,
    /** What he asked. */
    val question: String,
    /** The member who dissents alone this round ([RoomDissent]); null when none does. */
    val dissenter: Uuid? = null,
    /** "Hear X out" is on offer: a lone dissenter this round was not already being heard out. */
    val canHearOut: Boolean = false,
) {
    /**
     * Sum up while it can run; Decide when they disagree ([disagreement], or a split), unless it
     * was a vote; Hear X out for a lone dissenter still in the room ([members]; null = not checked).
     */
    fun chips(disagreement: Boolean, members: Collection<Uuid>? = null): List<RoomClosingChip> = buildList {
        if (canSumUp) add(RoomClosingChip.SUM_UP)
        if ((disagreement || split) && !wasVote && question.isNotBlank()) add(RoomClosingChip.DECIDE)
        if (canHearOut && dissenter != null && (members == null || dissenter in members)) add(RoomClosingChip.HEAR_OUT)
    }

    /** The words the line is made of ("%1$s agree", "%1$s and %2$s"): string resources in the app. */
    data class Words(val settled: String, val agree: String, val answered: String, val and: String, val separator: String)

    /**
     * "Settled · Rex and Axon agree · 38s", or "Settled · Axon and Rex answered" when nobody
     * agreed. [nameOf] is null for a member no longer in the room; [duration] is already in words.
     */
    fun text(words: Words, nameOf: (Uuid) -> String?, duration: String?): String {
        val agree = agreeing.mapNotNull(nameOf)
        val answer = answered.mapNotNull(nameOf)
        val clause = when {
            agree.size >= 2 -> words.agree.replace("%1\$s", namesInWords(agree, words))
            answer.isNotEmpty() -> words.answered.replace("%1\$s", namesInWords(answer, words))
            else -> null
        }
        return listOfNotNull(words.settled, clause, duration).joinToString(" · ")
    }

    companion object {
        private val UNSETTLED = setOf("stopped", "parked")

        /**
         * One soft tick when a round settles into its closing line: a round ran while the chat was
         * shown ([roundSeen]) and its line ([closing]) is there. A stopped round, or one where
         * everyone passed or failed, has no line and so no tick; nor has opening a chat on an old one.
         */
        fun settleBeat(roundSeen: Boolean, closing: RoomRoundSummary?): Boolean = roundSeen && closing != null

        /** Whole seconds (at least one), or null when no time was recorded. */
        fun secondsOf(ms: Long): Long? = ms.takeIf { it > 0 }?.let { ((it + 500) / 1000).coerceAtLeast(1) }

        /** "Rex", "Rex and Axon", "Rex, Juno and Axon". */
        fun namesInWords(names: List<String>, words: Words): String = when (names.size) {
            0 -> ""
            1 -> names.single()
            else -> words.and
                .replace("%1\$s", names.dropLast(1).joinToString(words.separator))
                .replace("%2\$s", names.last())
        }

        /**
         * The closing line of the round [record] describes, or null when it has none: no record,
         * stopped or waiting on his OK, nobody answered, or he has written since. [standing] and
         * [names] let the card's "disputed" name a lone dissenter ([RoomDissent]).
         */
        fun of(
            record: RoomRoundRecord?,
            messages: List<UIMessage>,
            hostId: Uuid,
            standing: RoomStanding? = null,
            names: Map<Uuid, String> = emptyMap(),
        ): RoomRoundSummary? {
            val anchorId = record?.anchorId ?: return null
            if (record.stopped || record.outcomes.any { it.outcome in UNSETTLED }) return null
            val start = messages.indexOfFirst { it.id.toString() == anchorId }
            if (start < 0) return null
            val round = messages.subList(start + 1, messages.size)
            if (round.any(RoomAside::opensRound)) return null
            val replies = roomShownReplies(round)
            val answered = replies.map { it.speakerId ?: hostId }.distinct()
            if (answered.isEmpty()) return null
            val anchor = messages[start]
            val question = anchor.toText().trim()
            val lone = RoomDissent.of(anchor, round, hostId, standing, names)
            return RoomRoundSummary(
                anchorId = anchor.id,
                agreeing = agreeing(replies, hostId),
                answered = answered,
                seconds = secondsOf(record.workedMs),
                receipts = record.receipts,
                canSumUp = RoomSumUp.anchorOf(messages, hostId) == anchor.id,
                split = round.any { message -> message.annotations.any { it is UIMessageAnnotation.RoomSplit } },
                wasVote = RoomDecide.isQuestion(question),
                question = question,
                dissenter = lone?.member,
                canHearOut = lone != null && !RoomDissent.heardOut(anchor, lone.member),
            )
        }

        /**
         * Who agreed with whom ([RoomIndependence.agreeing]: a fold, an agree-only answer or a 👍 on
         * another member's reply). The reply most agreed with wins (the earlier one on a tie); its
         * agreers come first, then its speaker.
         */
        private fun agreeing(replies: List<UIMessage>, hostId: Uuid): List<Uuid> {
            val agreers = LinkedHashMap<Uuid, MutableList<Uuid>>()
            RoomIndependence.agreeing(replies, hostId).forEach { agreement ->
                val list = agreers.getOrPut(agreement.with) { mutableListOf() }
                if (agreement.from !in list) list += agreement.from
            }
            val (agreedWith, by) = agreers.entries.maxByOrNull { it.value.size } ?: return emptyList()
            return by + agreedWith
        }
    }
}

/**
 * Each member's working time and cost in one round's turns (passes included: they were paid for),
 * in the order they first appear; a turn with no speaker is the host's. [costOf] prices one
 * member's turns, null when they have no price.
 */
fun roomReceipts(messages: List<UIMessage>, hostId: Uuid, costOf: (List<UIMessage>) -> Double?): List<RoomMemberReceipt> =
    messages.groupBy { it.speakerId ?: hostId }.map { (member, turns) ->
        RoomMemberReceipt(member = member.toString(), ms = turns.sumOf(::workedMs), costUsd = costOf(turns))
    }

/** From the message's start to its end; 0 while it is unfinished. */
private fun workedMs(message: UIMessage): Long {
    val end = message.finishedAt ?: return 0
    val endMs = end.toInstant(TimeZone.UTC).toEpochMilliseconds()
    return (endMs - message.createdAt.toInstant(TimeZone.UTC).toEpochMilliseconds()).coerceAtLeast(0)
}

/** The member ids that took part in the last round, in transcript order (passes included). */
internal fun List<UIMessage>.lastRoundSpeakers(): List<Uuid> {
    val lastUser = indexOfLast(RoomAside::opensRound)
    if (lastUser < 0) return emptyList()
    return drop(lastUser + 1)
        .filter { it.role == MessageRole.ASSISTANT }
        .mapNotNull { it.speakerId }
        .distinct()
}

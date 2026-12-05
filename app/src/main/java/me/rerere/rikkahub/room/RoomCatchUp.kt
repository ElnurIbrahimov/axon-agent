package me.rerere.rikkahub.room

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/**
 * C4 - the seen mark of a room: the time ([at]) of the newest message he has seen, kept per room in
 * its own small file (RoomSeenStore). It follows the newest message the room shows while it is on
 * screen, and once more as he leaves.
 */
object RoomSeen {

    /**
     * A local time as the mark stores it, read as if it were UTC. Message times are the phone's
     * local wall-clock time, so marks and messages compare correctly while the UTC offset stays the
     * same; after the offset changes, messages written since can be off by the difference.
     */
    fun msOf(time: LocalDateTime): Long = time.toInstant(TimeZone.UTC).toEpochMilliseconds()

    /**
     * When a message counts as said: when it finished, else when it started (his messages, and a
     * reply still being written). A reply he left mid-way is news once it finishes after the mark.
     */
    fun at(message: UIMessage): Long = msOf(message.finishedAt ?: message.createdAt)

    /** The newest of [messages], or null when there are none. */
    fun newestMs(messages: List<UIMessage>): Long? = messages.maxOfOrNull(::at)

    /**
     * Whether [message] shows in the room in any form: all but the app's own hidden messages (the
     * standup, a scheduled job's task). A folded near-copy shows as its "agrees" mark under the
     * reply it repeats, and an aside's line as its line. Every member reply the card can count
     * shows here too, so a fold that settles last is seen with its round.
     */
    fun shows(message: UIMessage): Boolean =
        !(message.role == MessageRole.USER && message.appOrigin != null && !RoomAside.isLine(message))

    /** The newest message the room shows in any form ([shows]): what the mark follows. */
    fun newestShownMs(messages: List<UIMessage>): Long? = newestMs(messages.filter(::shows))

    /** The mark once he has seen up to [newestMs]: it never goes back; a room with nothing shown is marked at 0. */
    fun next(current: Long?, newestMs: Long?): Long = maxOf(current ?: 0L, newestMs ?: 0L)
}

/** Where each room's seen mark is kept (RoomSeenStore in the app). */
interface RoomSeenMarks {
    /** The room's mark, or null when it has none yet. */
    fun mark(room: Uuid): Long?

    /** He has seen up to [newestMs]; the mark never goes back. */
    fun advance(room: Uuid, newestMs: Long?)

    /** His own messages typed in this room in the app. */
    fun typedHere(room: Uuid): Set<Uuid>
}

/**
 * The visits to one room, kept by its chat's view model so a screen made again cannot restart
 * them. [begin] each time the room comes on screen; the next [see] notes where the mark stood and
 * how far the visit reaches, and every [see] moves the mark to the newest message shown; [leave]
 * moves it once more.
 */
class RoomSeenVisits(private val room: Uuid, private val marks: RoomSeenMarks) {
    private var fresh = true

    /** This visit, or null before the room was first seen. */
    var current: RoomCatchUpVisit? = null
        private set

    fun begin() {
        fresh = true
    }

    /** The room is on screen showing up to [newestShownMs]; [newestMs] is the newest message of all. */
    fun see(newestShownMs: Long?, newestMs: Long?): RoomCatchUpVisit? {
        if (fresh) {
            fresh = false
            current = RoomCatchUpVisit(seenMs = marks.mark(room), upToMs = newestMs ?: 0L, typedHere = marks.typedHere(room))
        }
        marks.advance(room, newestShownMs)
        return current
    }

    fun leave(newestShownMs: Long?) = marks.advance(room, newestShownMs)

    /** Tapped or scrolled away: gone for the rest of this visit. */
    fun dismiss(): RoomCatchUpVisit? {
        current = current?.copy(dismissed = true)
        return current
    }
}

/** One visit to a room: where the mark stood when he came back, and how far "since you left" reaches. */
data class RoomCatchUpVisit(
    /** The mark as it stood when the visit began; null when the room had none yet (no card). */
    val seenMs: Long?,
    /** The newest message's time ([RoomSeen.at]) when the visit began: what lands while he is here is not "since you left". */
    val upToMs: Long,
    /** His own messages typed in the app (never unseen). */
    val typedHere: Set<Uuid> = emptySet(),
    /** Tapped or scrolled away: gone until a later visit brings new activity. */
    val dismissed: Boolean = false,
)

/** Who settled what in the latest round he missed, from what the app already has. */
sealed interface RoomCatchUpSettled {
    /** A vote: the members who picked the winning option. */
    data class Picked(val members: List<Uuid>, val choice: String) : RoomCatchUpSettled

    /** The round's standing: what they agree on, in its own words. */
    data class Agreed(val what: String, val dissenter: Uuid?) : RoomCatchUpSettled

    /** The round line: who agrees (two or more, else none) and the lone dissenter. */
    data class Agree(val members: List<Uuid>, val dissenter: Uuid?) : RoomCatchUpSettled
}

/**
 * "Since you left · 2 rounds · Rex and Vera picked Bolt · 1 question waits for you", with the faces
 * of the members who spoke ([faces], in the order they first spoke, and [moreFaces] beyond them).
 */
data class RoomCatchUpCard(
    val rounds: Int,
    val settled: RoomCatchUpSettled?,
    /** Members waiting on him: steps to approve, questions to answer, raised hands. */
    val waiting: Int,
    val faces: List<Uuid>,
    val moreFaces: Int,
    /** Where a tap goes: the first new message the room shows. */
    val firstId: Uuid,
) {
    /**
     * The card's words, string resources in the app; [rounds] and [waiting] come already counted
     * ([waiting] null when nothing waits).
     */
    data class Words(
        val since: String,
        val rounds: String = "",
        val waiting: String? = null,
        val picked: String,
        val agreed: String,
        val agree: String,
        val dissents: String,
        val and: String,
        val separator: String,
    )

    /** The whole line; [nameOf] is null for a member no longer in the room. */
    fun text(words: Words, nameOf: (Uuid) -> String?): String =
        listOfNotNull(words.since, words.rounds, settledText(words, nameOf), words.waiting?.takeIf { waiting > 0 })
            .filter { it.isNotBlank() }
            .joinToString(SEPARATOR)

    /** "Rex and Vera picked Bolt", "Agreed: the Memmo", "Rex and Axon agree · Vera dissents"; null when nothing settled. */
    fun settledText(words: Words, nameOf: (Uuid) -> String?): String? {
        fun names(members: List<Uuid>) =
            RoomRoundSummary.namesInWords(members.mapNotNull(nameOf), RoomRoundSummary.Words("", "", "", words.and, words.separator))
        fun dissent(member: Uuid?) = member?.let(nameOf)?.let { words.dissents.replace("%1\$s", it) }
        val parts = when (val said = settled) {
            null -> emptyList()
            is RoomCatchUpSettled.Picked -> listOfNotNull(
                names(said.members).takeIf { it.isNotEmpty() }?.let { who -> words.picked.replace("%1\$s", who).replace("%2\$s", said.choice) },
            )
            is RoomCatchUpSettled.Agreed -> listOfNotNull(words.agreed.replace("%1\$s", said.what), dissent(said.dissenter))
            is RoomCatchUpSettled.Agree -> listOfNotNull(
                names(said.members).takeIf { said.members.size >= 2 && it.isNotEmpty() }?.let { words.agree.replace("%1\$s", it) },
                dissent(said.dissenter),
            )
        }
        return parts.joinToString(SEPARATOR).ifEmpty { null }
    }

    companion object {
        const val SEPARATOR = " · "
    }
}

/**
 * C4 - catch me up. Rooms keep talking while he is away (Telegram, the morning standup, a scheduled
 * job); coming back, one card at the top says what happened. A pure summary of what the app already
 * has: the transcript after the seen mark, the room's last round record and its standing. No model.
 */
object RoomCatchUp {

    /** Faces on the card; the rest are counted. */
    const val MAX_FACES = 4

    /** The standing's words are cut to about this many characters on the card. */
    const val WHAT_MAX = 80

    private const val RAISED_HAND = "passed"

    /**
     * What happened since the mark, up to the visit's start, in order: member replies, his messages
     * from Telegram, the app's own messages that start rounds (the standup, a scheduled job). Never
     * his own messages typed in the app, nor an aside's line (his own doing, and no round).
     *
     * Each message is read as it stood when the visit began ([RoomCatchUpVisit.upToMs]): one begun
     * since is not "since you left", and a reply still being written then counts from its start,
     * so one he watches finish neither joins the card nor leaves it. A held reply is the exception:
     * one begun after he left and before he came back, but put in the chat only when its turn to
     * show comes during the visit, does join the card then.
     */
    fun unseen(messages: List<UIMessage>, visit: RoomCatchUpVisit): List<UIMessage> {
        val seen = visit.seenMs ?: return emptyList()
        return messages.filter { message ->
            began(message, visit) && atStart(message, visit) > seen &&
                !RoomAside.isLine(message) && !typedHere(message, visit.typedHere)
        }
    }

    /**
     * Where a tap on the card lands: the row of its first new message ([firstId]), else (a reply
     * folded under another has none) its round opener's row, else the nearest row after it. Null
     * when none has a row ([hasRow]).
     */
    fun rowFor(messages: List<UIMessage>, firstId: Uuid, hasRow: (Uuid) -> Boolean): Uuid? {
        if (hasRow(firstId)) return firstId
        val index = messages.indexOfFirst { it.id == firstId }
        if (index < 0) return null
        val opener = messages[roundStart(messages, index)]
        if (RoomAside.opensRound(opener) && hasRow(opener.id)) return opener.id
        return messages.drop(index + 1).firstOrNull { hasRow(it.id) }?.id
    }

    private fun began(message: UIMessage, visit: RoomCatchUpVisit): Boolean = RoomSeen.msOf(message.createdAt) <= visit.upToMs

    /** [RoomSeen.at] as the message stood when the visit began: a reply finished since counts from its start. */
    private fun atStart(message: UIMessage, visit: RoomCatchUpVisit): Long =
        RoomSeen.at(message).takeIf { it <= visit.upToMs } ?: RoomSeen.msOf(message.createdAt)

    /** A member's words (a whisper's answer too), or a step waiting on him; not a pass or a failure. */
    fun isMemberReply(message: UIMessage): Boolean =
        message.role == MessageRole.ASSISTANT && !RoomPass.isDropped(message) &&
            (message.toText().isNotBlank() || message.parts.any { it is UIMessagePart.Tool && it.isPending })

    /**
     * The card for [visit], or null: no mark yet, dismissed, or no member reply he has not seen.
     * [names] is the roster (member id to name): only its members get a face or a name.
     */
    fun card(
        messages: List<UIMessage>,
        visit: RoomCatchUpVisit,
        hostId: Uuid,
        names: Map<Uuid, String>,
        record: RoomRoundRecord?,
        standing: RoomStanding? = null,
    ): RoomCatchUpCard? {
        if (visit.dismissed) return null
        val unseen = unseen(messages, visit)
        val replies = unseen.filter(::isMemberReply)
        if (replies.isEmpty()) return null
        val speakers = replies.map { it.speakerId ?: hostId }.distinct().filter { it in names }
        val first = unseen.firstOrNull { (RoomAside.opensRound(it) && it.appOrigin == null) || (isMemberReply(it) && !isFolded(it)) }
            ?: replies.first()
        // The rounds he missed: from the first unseen message's round to the visit's start.
        val from = roundStart(messages, messages.indexOfFirst { it.id == unseen.first().id })
        val missed = messages.subList(from, messages.size).filter { began(it, visit) }
        return RoomCatchUpCard(
            rounds = maxOf(unseen.count(RoomAside::opensRound), 1),
            settled = settled(messages, roundStart(messages, messages.indexOfFirst { it.id == replies.last().id }), hostId, names, record, standing),
            waiting = waiting(missed, record),
            faces = speakers.take(MAX_FACES),
            moreFaces = (speakers.size - MAX_FACES).coerceAtLeast(0),
            firstId = first.id,
        )
    }

    private fun typedHere(message: UIMessage, typed: Set<Uuid>): Boolean =
        message.role == MessageRole.USER && message.appOrigin == null && message.id in typed

    private fun isFolded(message: UIMessage): Boolean = roomReasonOf(message) == ROOM_FOLDED_REASON

    /** The index of the message that opened the round [index] is in (or [index] itself before any). */
    private fun roundStart(messages: List<UIMessage>, index: Int): Int =
        (index downTo 0).firstOrNull { RoomAside.opensRound(messages[it]) } ?: index.coerceAtLeast(0)

    /**
     * Who settled what in the round opened at [anchorIndex]: a vote's pick, else what its standing
     * says they agree on, else its round line (who agrees, the lone dissenter). Null when none applies.
     */
    private fun settled(
        messages: List<UIMessage>,
        anchorIndex: Int,
        hostId: Uuid,
        names: Map<Uuid, String>,
        record: RoomRoundRecord?,
        standing: RoomStanding?,
    ): RoomCatchUpSettled? {
        val anchor = messages.getOrNull(anchorIndex)?.takeIf(RoomAside::opensRound) ?: return null
        val round = messages.drop(anchorIndex + 1).takeWhile { !RoomAside.opensRound(it) }
        if (RoomDecide.isQuestion(anchor.toText())) {
            RoomDecide.pick(round, hostId)?.let { pick ->
                val who = pick.members.filter { it in names }
                if (who.isNotEmpty()) return RoomCatchUpSettled.Picked(who, pick.choice)
            }
        }
        val summary = record?.takeIf { it.anchorId == anchor.id.toString() }
            ?.let { RoomRoundSummary.of(it, messages, hostId, standing, names) }
        val dissenter = summary?.dissenter?.takeIf { it in names }
        val agreed = standing?.takeIf { it.anchorId == anchor.id.toString() }?.agreed?.let(::clip).orEmpty()
        if (agreed.isNotEmpty()) return RoomCatchUpSettled.Agreed(agreed, dissenter)
        val agreeing = summary?.agreeing.orEmpty().filter { it in names }.takeIf { it.size >= 2 }.orEmpty()
        if (agreeing.isNotEmpty() || dissenter != null) return RoomCatchUpSettled.Agree(agreeing, dissenter)
        return null
    }

    /**
     * Members waiting on him, as the app marks them: each step to approve or question to answer
     * (a pending call), and each raised hand of the last round when he missed it.
     */
    private fun waiting(missed: List<UIMessage>, record: RoomRoundRecord?): Int {
        val pending = missed.sumOf { message -> message.parts.count { it is UIMessagePart.Tool && it.isPending } }
        val hands = record?.takeIf { r -> missed.any { it.id.toString() == r.anchorId } }
            ?.outcomes?.count { it.outcome == RAISED_HAND && !it.gist.isNullOrBlank() } ?: 0
        return pending + hands
    }

    private fun clip(text: String): String {
        val flat = text.replace(Regex("\\s+"), " ").trim().trimEnd('.', '。')
        return if (flat.length <= WHAT_MAX) flat else flat.take(WHAT_MAX - 1).trimEnd() + "…"
    }
}

package me.rerere.rikkahub.room

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import kotlin.uuid.Uuid

/**
 * C1 - the lone dissent spotlight. When exactly one member disagrees (its line pushed back on the
 * lead, or the standing card names it alone as disputing) while at least two others, the host
 * counted, agree or answered without disputing, its reply never folds, it is marked "dissents",
 * and the closing line offers "Hear X out". Everyone-at-once rounds have no detector (as for the
 * comeback), so they never show one. No model call: read from the transcript and the card.
 */
object RoomDissent {

    /** A chime-in's line added something new ([UIMessageAnnotation.RoomTurn.stance]). */
    const val ADD = "add"

    /** A chime-in's line pushed back on the lead. */
    const val PUSH_BACK = "push_back"

    /** [member] dissents alone in its round; [messageId] is the reply that says so. */
    data class Lone(val member: Uuid, val messageId: Uuid)

    /** Rounds where everyone answered without reading each other. */
    private val BLIND = setOf("wave", "everyone", "panel", "standup")

    /** Letters that would make a name part of a longer word (a Latin name may touch Chinese text). */
    private const val WORD = "[\\p{IsLatin}\\p{IsCyrillic}\\p{N}]"

    /** What the call after the lead gave this reply's turn to say, or null. */
    fun stanceOf(message: UIMessage): String? =
        message.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().firstOrNull()?.stance

    /** [message] recording its turn's [stance] and its one line [gist]; unchanged without a stance. */
    fun stamped(message: UIMessage, stance: String?, gist: String?): UIMessage {
        if (stance == null) return message
        val line = gist?.replace("@", "")?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotBlank() }
        return message.copy(
            annotations = message.annotations.map { if (it is UIMessageAnnotation.RoomTurn) it.copy(stance = stance, gist = line) else it },
        )
    }

    /**
     * The lone dissent of the round [anchor] opened ([round]: what followed it), or null.
     *
     * When anyone pushed back this round, the push backs alone decide. Otherwise the standing card
     * may name one ([standing], only when it describes this round; [names] find who it names), and
     * only a member that answered this round, is not its lead or the host, and whose line did not
     * merely add: the card is free text, and naming the lead or an adder is how it describes them,
     * not a dissent.
     */
    fun of(anchor: UIMessage?, round: List<UIMessage>, hostId: Uuid, standing: RoomStanding?, names: Map<Uuid, String>): Lone? {
        val replies = roomShownReplies(round.takeWhile { !RoomAside.opensRound(it) })
        if (replies.isEmpty() || replies.any { roomReasonOf(it) in BLIND }) return null
        fun speaker(message: UIMessage) = message.speakerId ?: hostId
        val repliers = replies.map(::speaker).toSet()
        val agreements = RoomIndependence.agreeing(replies, hostId)
        val gave = agreements.map { it.from }.toSet()
        val got = agreements.map { it.with }.toSet()
        val pushedBack = replies.filter { stanceOf(it) == PUSH_BACK }.map(::speaker).toSet()
        val dissenters = pushedBack.ifEmpty {
            val lead = speaker(replies.first())
            val added = replies.filter { stanceOf(it) == ADD }.map(::speaker).toSet()
            val named = standing
                ?.takeIf { anchor != null && it.anchorId == anchor.id.toString() && it.disagrees }
                ?.let { namedAlone(it.disputed, repliers - lead - hostId - added, names) }
            setOfNotNull(named)
        }
        val dissenter = dissenters.singleOrNull() ?: return null
        // Agreeing with someone, or being agreed with (a host's 👍 on the push back), is not alone.
        if (dissenter in gave || dissenter in got) return null
        if (((repliers + gave) - dissenter).size < 2) return null
        val reply = replies.firstOrNull { speaker(it) == dissenter && stanceOf(it) == PUSH_BACK }
            ?: replies.lastOrNull { speaker(it) == dissenter }
            ?: return null
        return Lone(dissenter, reply.id)
    }

    /** Every round's lone dissent in [messages]: the dissenting reply's id -> its member. */
    fun marks(messages: List<UIMessage>, hostId: Uuid, standing: RoomStanding?, names: Map<Uuid, String>): Map<Uuid, Uuid> =
        RoomIndependence.rounds(messages)
            .mapNotNull { round -> of(round.anchor, round.replies, hostId, standing, names) }
            .associate { it.messageId to it.member }

    /** The round [anchor] opened was already hearing [member] out: not offered again. */
    fun heardOut(anchor: UIMessage?, member: Uuid): Boolean = anchor?.let(RoomProjection::hearOutFor) == member

    /** The one member of [among] that [text] names, or null when it names none or several. */
    internal fun namedAlone(text: String, among: Set<Uuid>, names: Map<Uuid, String>): Uuid? =
        among.filter { member ->
            val name = names[member]?.trim()?.takeIf { it.isNotEmpty() } ?: return@filter false
            Regex("(?<!$WORD)" + Regex.escape(name) + "(?!$WORD)", RegexOption.IGNORE_CASE).containsMatchIn(text)
        }.singleOrNull()
}

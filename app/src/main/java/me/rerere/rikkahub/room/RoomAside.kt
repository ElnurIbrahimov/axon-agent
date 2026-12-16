package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.model.updateRoomMessage
import kotlin.uuid.Uuid

/**
 * C3 - take it aside. One reply is talked through in private with one or two members, in a room of
 * its own: a child conversation whose [RoomConfig.asideOf] is the room and [RoomConfig.asideFrom]
 * the reply. Closing it brings one line back to the room: "Aside · Rex, Vera: <result> · open".
 *
 * The line is a message the app writes ([ORIGIN]), never his: it starts no round, the round logic
 * reads past it ([opensRound], [lastUser]), and the members read it as plain text,
 * "(Aside with Rex, Vera: <result>)".
 */
object RoomAside {

    /** [UIMessageAnnotation.RoomTurn.reason] of an aside's line. */
    const val REASON = "aside"

    /** `appOrigin` of an aside's line in its room. */
    const val ORIGIN = "room_aside"

    /** `appOrigin` of the note a one-member aside opens with (its member reads no room rules). */
    const val CONTEXT_ORIGIN = "room_aside_context"

    /** An aside has one or two members. */
    const val MAX_MEMBERS = 2

    /** About this much of the reply goes into the aside's purpose. */
    const val QUOTE_MAX = 600

    /** The summary call says what the aside came to in at most this many words. */
    const val RESULT_WORDS = 12

    /** The longest result the line carries (a language without spaces has no words to count). */
    const val RESULT_MAX = 100

    /** The fallback result: the last reply's first sentence, cut to this length. */
    const val FALLBACK_MAX = 120

    private const val ROOM_NAME_MAX = 80
    private const val TURN_MAX = 1_200
    private const val TRANSCRIPT_MAX = 6_000

    private val SPACES = Regex("\\s+")
    private val SENTENCE_END = Regex("[.!?。！？](\\s|$)")
    private val LABEL = Regex("^(?:[-*•]\\s*)?\\**(?:result|summary|outcome|line|answer)\\**\\s*[:：]\\s*\\**", RegexOption.IGNORE_CASE)
    private val MARKS = Regex("\\*\\*|__|`")
    private val LINE_MARK = Regex("^\\s*(?:#{1,6}|>|[-*•]|\\d+[.)])\\s+")
    private val QUOTES = charArrayOf('"', '\'', '“', '”', '‘', '’', '「', '」', '*', ' ')

    /** An aside's line in its room. */
    fun isLine(message: UIMessage): Boolean = message.role == MessageRole.USER && message.appOrigin == ORIGIN

    /**
     * A user message that opens a round: his, or one the app wrote to drive a run. An aside's line
     * does not, nor a crew task's hidden record of its helpers' results (B7, it drives nothing).
     */
    fun opensRound(message: UIMessage): Boolean =
        message.role == MessageRole.USER && !isLine(message) &&
            message.appOrigin != me.rerere.rikkahub.data.ai.tools.CrewNotes.CREW_RESULTS_ORIGIN

    /** The newest message a round answers (see [opensRound]); posting an aside's line never changes it. */
    fun lastUser(messages: List<UIMessage>): UIMessage? = messages.lastOrNull(::opensRound)

    /** The aside a line reports. */
    fun asideOf(line: UIMessage): Uuid? = turnOf(line)?.aside?.let(::parseId)

    /** Who was in the aside a line reports. */
    fun membersOf(line: UIMessage): List<Uuid> = turnOf(line)?.asideWith.orEmpty().mapNotNull(::parseId)

    /** What the aside a line reports came to. */
    fun resultOf(line: UIMessage): String = turnOf(line)?.gist.orEmpty()

    /** The newest member reply a line's result read; null on a line saved before it was recorded. */
    fun upToOf(line: UIMessage): Uuid? = turnOf(line)?.asideUpTo?.let(::parseId)

    /** [room] already carries [asideId]'s line read up to [newest]: closing it again brings nothing new. */
    fun upToDate(room: List<UIMessage>, asideId: Uuid, newest: Uuid): Boolean =
        room.any { isLine(it) && asideOf(it) == asideId && upToOf(it) == newest }

    /** The asides the lines in [messages] report. */
    fun asidesIn(messages: List<UIMessage>): Set<Uuid> = messages.filter(::isLine).mapNotNullTo(HashSet(), ::asideOf)

    /** "Take this aside with…" is offered in a room, not inside an aside (no aside of an aside). */
    fun canTakeAside(config: RoomConfig): Boolean = config.asideOf == null

    /** A room writes Today's minutes; an aside does not (its result is its line in the room). */
    fun writesMinutes(config: RoomConfig): Boolean = config.asideOf == null

    /** "Rex, Vera": blank names left out. */
    fun names(names: List<String>, separator: String = ", "): String =
        names.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(separator)

    /** The picker: one or two members. The last one stays picked; a third is not added. */
    fun toggle(picked: List<Uuid>, member: Uuid): List<Uuid> = when {
        member in picked -> if (picked.size > 1) picked - member else picked
        picked.size >= MAX_MEMBERS -> picked
        else -> picked + member
    }

    /**
     * What the aside is for, as its members read it in the room rules ([RoomConfig.purpose]): the
     * room it came from and the reply under its speaker's name, cut to about [QUOTE_MAX] characters.
     */
    fun purpose(room: String, speaker: String, reply: String): String {
        val from = flatten(room).take(ROOM_NAME_MAX)
        val head = if (from.isEmpty()) "talking through one reply from the room" else "talking through one reply from the room \"$from\""
        return "$head. ${speaker.trim().ifBlank { "A member" }} wrote: \"${clip(flatten(reply), QUOTE_MAX)}\""
    }

    /**
     * The aside's own settings, from the room's: how it answers, its budget, hand-offs, and the
     * voices and per-room models of [members] only. A voice that answers only when named would
     * never speak in a talk he started with it, so it reads as normal here. Nothing of the room's
     * spend, rounds, task, minutes or standup comes along.
     */
    fun config(room: RoomConfig, roomId: Uuid, from: Uuid, members: List<Uuid>, purpose: String): RoomConfig {
        val keep = members.mapTo(HashSet()) { it.toString() }
        return RoomConfig(
            voices = room.voices.filter { (id, voice) -> id in keep && voice != RoomVoice.NAMED_ONLY },
            models = room.models.filterKeys { it in keep },
            dailyCapUsd = room.dailyCapUsd,
            capChosen = room.capChosen,
            // Its purpose quotes a reply, so it talks the way its room does.
            kind = room.kindOf(),
            agentTalk = room.agentTalk,
            purpose = purpose,
            asideOf = roomId,
            asideFrom = from,
        )
    }

    /**
     * The aside on [reply] with [members] (the first hosts it): a room of its own, titled [title].
     * A room of one runs as a 1:1 chat, which reads no room rules, so its member gets the same
     * words as a note the app writes before his first message (hidden in the chat).
     */
    fun child(room: Conversation, reply: UIMessage, members: List<Uuid>, names: Map<Uuid, String>, title: String): Conversation {
        require(members.size in 1..MAX_MEMBERS) { "an aside has one or two members" }
        val speaker = reply.speakerId ?: room.roomHostId ?: room.assistantId
        val purpose = purpose(room.title.ifBlank { room.roomConfig.purpose }, names[speaker].orEmpty(), reply.toText())
        val note = if (members.size == 1) {
            listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(UIMessagePart.Text("(From the app: this chat is for $purpose. Answer what comes next with that in mind.)")),
                    appOrigin = CONTEXT_ORIGIN,
                ).toMessageNode(),
            )
        } else {
            emptyList()
        }
        return Conversation(
            assistantId = members.first(),
            title = title,
            messageNodes = note,
            participants = members,
            roomHostId = members.first(),
            roomMode = room.roomMode.takeIf { it.isRoom } ?: RoomMode.MENTION,
            roomConfig = config(room.roomConfig, room.id, reply.id, members, purpose),
            isEphemeral = room.isEphemeral,
        )
    }

    /** The members' replies in an aside: what they wrote (no passes, failures, blanks or folded copies). */
    fun memberReplies(messages: List<UIMessage>): List<UIMessage> = roomShownReplies(messages)

    /** The aside as the summary call reads it: his messages and the members' replies, the newest kept. */
    fun transcript(messages: List<UIMessage>, hostId: Uuid, names: Map<Uuid, String>, owner: String): String {
        val replies = memberReplies(messages).mapTo(HashSet()) { it.id }
        val lines = messages.mapNotNull { message ->
            val who = when {
                RoomProjection.isOwnerTurn(message) -> owner
                message.id in replies -> names[message.speakerId ?: hostId]?.ifBlank { null } ?: "A member"
                else -> null
            } ?: return@mapNotNull null
            clip(flatten(message.toText()), TURN_MAX).takeIf { it.isNotEmpty() }?.let { "$who: $it" }
        }
        val kept = ArrayDeque<String>()
        var room = TRANSCRIPT_MAX
        for (line in lines.asReversed()) {
            if (line.length > room) break
            room -= line.length + 1
            kept.addFirst(line)
        }
        return kept.joinToString("\n")
    }

    /** The one fast call's prompt: what the aside came to, in at most [RESULT_WORDS] words. */
    fun prompt(transcript: String, together: String, owner: String): String =
        "$owner talked something through in private with ${together.ifBlank { "a colleague" }}. Their side talk:\n\n" +
            "$transcript\n\n" +
            "In at most $RESULT_WORDS words, say what it settled or found, for the rest of the room. " +
            "Answer with that line only: no quotes, no full stop."

    /** The summary call's answer as a result: its first line, at most [RESULT_WORDS] words; null when there is none. */
    fun cleanResult(raw: String?): String? {
        val first = raw?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() } ?: return null
        val text = flatten(first.replace(LABEL, "").replace(MARKS, "")).trim(*QUOTES).trimEnd('.', '。').trim(*QUOTES)
        if (text.isEmpty()) return null
        val words = text.split(' ')
        val short = if (words.size > RESULT_WORDS) {
            words.take(RESULT_WORDS).joinToString(" ").trimEnd(',', ';', ':', '-', '—') + "…"
        } else {
            text
        }
        return clip(short, RESULT_MAX)
    }

    /**
     * The last member reply's first sentence (within its first line: a heading or a list item ends
     * there too), trimmed: the result when the summary call fails.
     */
    fun fallback(replies: List<UIMessage>): String? {
        val text = replies.lastOrNull()?.toText() ?: return null
        val first = text.lineSequence()
            .map { flatten(it.replace(LINE_MARK, "").replace(MARKS, "")) }
            .firstOrNull { it.isNotEmpty() } ?: return null
        val end = SENTENCE_END.find(first)?.range?.first?.plus(1) ?: first.length
        return clip(first.substring(0, end).trim().trimEnd('.', '。'), FALLBACK_MAX).takeIf { it.isNotEmpty() }
    }

    /** The line's result: the summary when it is usable, else the [fallback]. */
    fun result(summary: String?, replies: List<UIMessage>): String? = cleanResult(summary) ?: fallback(replies)

    /** What the members read: "(Aside with Rex, Vera: settled on the Baku venue)". */
    fun memberText(together: String, result: String): String =
        if (together.isBlank()) "(Aside: $result)" else "(Aside with $together: $result)"

    /**
     * The line that reports [asideId] to its room: who was in it ([members], [together] in words),
     * its [result], and the newest member reply that result read ([upTo]).
     */
    fun line(asideId: Uuid, members: List<Uuid>, together: String, result: String, upTo: Uuid? = null): UIMessage = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(memberText(together, result))),
        annotations = listOf(
            UIMessageAnnotation.RoomTurn(
                reason = REASON,
                gist = result,
                aside = asideId.toString(),
                asideWith = members.map { it.toString() },
                asideUpTo = upTo?.toString(),
            ),
        ),
        appOrigin = ORIGIN,
    )

    /**
     * [room] with [line]: in place of the same aside's earlier line (where it stood), else at the
     * end, but before the replies at the end that wait on his approval. Those stay last: an
     * approval resumes the last message (a room that takes turns resumes through the ordinary
     * turn, which reads its tools there), and "waiting on you" and Telegram read it there too.
     */
    fun withLine(room: Conversation, line: UIMessage): Conversation {
        val aside = asideOf(line) ?: return room
        val earlier = room.currentMessages.firstOrNull { isLine(it) && asideOf(it) == aside }
        if (earlier != null) return room.updateRoomMessage(earlier.id) { line.copy(id = it.id, createdAt = it.createdAt) }
        val waiting = room.messageNodes.takeLastWhile { node ->
            node.currentMessage.parts.any { it is UIMessagePart.Tool && it.isPending }
        }.size
        val at = room.messageNodes.size - waiting
        return room.copy(messageNodes = room.messageNodes.take(at) + line.toMessageNode() + room.messageNodes.drop(at))
    }

    /** [text] cut to [max] characters, at a word when one is near, with "…". */
    internal fun clip(text: String, max: Int): String {
        if (text.length <= max) return text
        val cut = text.take(max)
        val space = cut.lastIndexOf(' ')
        return (if (space >= max * 2 / 3) cut.take(space) else cut).trimEnd(',', ';', ':', ' ') + "…"
    }

    private fun flatten(text: String): String = text.replace(SPACES, " ").trim()

    private fun turnOf(message: UIMessage): UIMessageAnnotation.RoomTurn? =
        message.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().firstOrNull { it.reason == REASON }

    private fun parseId(raw: String): Uuid? = try {
        Uuid.parse(raw)
    } catch (notAnId: IllegalArgumentException) {
        null
    }
}

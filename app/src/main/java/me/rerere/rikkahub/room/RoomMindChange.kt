package me.rerere.rikkahub.room

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/**
 * C2 - the mind-change trail. A member changes its mind on its second turn on the same owner
 * message, after reading the others: the react round after a blind wave, the host answering a push
 * back, or an answer to a dissenter's case ([TURNS]). It says so itself ("CHANGED: <earlier view>"
 * at the start of its reply, stripped before anyone sees it), or a 👍 says it: the host's on the
 * push back, or one on the dissenter's case from a member that had not pushed back. A react-round
 * change whose own reply does not carry it (a 👍, or only its view) is marked on its blind answer.
 *
 * The reply is marked "Vera changed their mind · was: …"; a tap asks one fast call what moved it,
 * once, and keeps the answer on the reply. Detection itself makes no call.
 */
object RoomMindChange {

    /** The line the three turns' cues end with. */
    const val CUE = "If you have changed your mind, begin with CHANGED: <your earlier view in a few words>, then your answer."

    /** A colleague gave a fact, number or reason the member did not have. */
    const val NEW_FACT = "new_fact"

    /** No new reason: the member went with the others. */
    const val MAJORITY = "majority"

    /** "was" is at most this long. */
    const val WAS_MAX = 80

    /** Where a mind can change: a member's second turn on the same owner message, after reading the others. */
    val TURNS: Set<WakeReason> = setOf(WakeReason.REACT, WakeReason.COMEBACK, WakeReason.HEAR_OUT_REPLY)

    private val TURN_WIRES: Set<String> = TURNS.mapTo(HashSet()) { it.wire }

    private const val EMPHASIS = "(?:\\*\\*|__|\\*|_)?"

    /** In capitals, as the cue writes it: "Changed: the endpoint moved…" is an answer, not a marker. */
    private val MARKER = Regex("^\\s*$EMPHASIS\\s*CHANGED\\s*$EMPHASIS\\s*[:：][ \\t]*$EMPHASIS[ \\t]*")

    /** Where a view ends on its line: a sentence end (not a decimal point), or a dash between words. */
    private val VIEW_END = Regex("[.!?](?=[\\s*_\"'”’)]|$)|[。！？；;]|\\s+[—–-]\\s+|——|—")
    private val COMMA = Regex("[,，、]")

    /** Bold or italics left open by the view, before the answer's words. */
    private val LOOSE_EMPHASIS = Regex("^[*_]+(?=\\s|$)")
    private val SENTENCE_END = Regex("[.!?](?=\\s|$)|[。！？]")
    private val WHITESPACE = Regex("\\s+")
    private const val QUOTES = "\"'“”‘’「」『』"

    private val LABEL_LINE = Regex(
        "^[ \\t]*$EMPHASIS[ \\t]*LABEL[ \\t]*$EMPHASIS[ \\t]*[:：](.*)$",
        setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE),
    )
    private val SENTENCE_AT = Regex(
        "^[ \\t]*$EMPHASIS[ \\t]*SENTENCE[ \\t]*$EMPHASIS[ \\t]*[:：][ \\t]*$EMPHASIS",
        setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE),
    )

    /** Between the sentence and the colleague's name. */
    private val BY = Regex("\\s+[—–-]\\s+|\\s*[—–]\\s*")

    private const val TEXT_MAX = 1_500
    private const val COLLEAGUES_MAX = 8

    /** A quoted sentence has at least this many words ("Chiado" alone moved nobody). */
    private const val QUOTE_MIN_WORDS = 4

    /** A word: a run of letters or digits; in Chinese or Japanese each character counts as one. */
    private val WORD = Regex("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}]|[\\p{L}\\p{N}&&[^\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}]]+")

    /** A reply that opened with the marker: the earlier [view] ("" when it gave none) and the rest, its [answer]. */
    data class Marker(val view: String, val answer: String)

    /**
     * The marker at the very start of [text] (bold or italics around it, a full-width colon and
     * leading spaces are fine; so is the speaker's own leaked label, [selfName]), or null. The view
     * ends at the end of its line, a sentence end or a dash; once the turn has [settled], also at a
     * comma when nothing else leaves an answer (while it streams that would make the bubble jump).
     * Its answer may still be empty (a reply still being written, or one that was only its view).
     */
    fun parse(text: String, selfName: String = "", settled: Boolean = true): Marker? {
        val body = unlabelled(text, selfName)
        val match = MARKER.find(body) ?: return null
        val rest = body.substring(match.range.last + 1)
        val lineEnd = rest.indexOf('\n').let { if (it < 0) rest.length else it }
        val end = VIEW_END.find(rest.substring(0, lineEnd))
        var view: String
        var answer: String
        when {
            end != null -> {
                view = rest.substring(0, end.range.first)
                answer = rest.substring(end.range.last + 1)
            }
            lineEnd < rest.length -> {
                view = rest.substring(0, lineEnd)
                answer = rest.substring(lineEnd + 1)
            }
            else -> {
                view = rest
                answer = ""
            }
        }
        if (settled && answer.isBlank()) {
            COMMA.find(view)?.let { comma ->
                answer = rest.substring(comma.range.last + 1)
                view = view.substring(0, comma.range.first)
            }
        }
        return Marker(cleanView(view), answer.trimStart().replaceFirst(LOOSE_EMPHASIS, "").trimStart())
    }

    /**
     * [text] without an opening marker, read as a reply still being written (no comma ends the
     * view): empty while the view is unfinished. Unchanged when there is no marker.
     */
    fun withoutMarker(text: String, selfName: String = ""): String = parse(text, selfName, settled = false)?.answer ?: text

    /**
     * A finished turn of [reason] read for its marker: [text] is what it is judged as. A reply that
     * is only its marker is a 👍 on what it answers for a comeback or an answer to a dissenter's
     * case (they concede), and its view as plain words for a react-round reply ([viewOnly]: that
     * reply is not itself marked; its blind answer is).
     */
    data class Read(val text: String, val marker: Marker?, val viewOnly: Boolean = false)

    fun read(reason: WakeReason, text: String, selfName: String = ""): Read {
        val marker = if (reason in TURNS) parse(text, selfName) else null
        return when {
            marker == null -> Read(text, null)
            marker.answer.isNotBlank() -> Read(marker.answer.trim(), marker)
            reason == WakeReason.REACT -> Read(afterMarker(text, selfName).trim(), marker, viewOnly = true)
            else -> Read(RoomCommit.AGREE_EMOJI, marker)
        }
    }

    /** What a finished turn of [reason] really answers ([read]). */
    fun answer(reason: WakeReason, text: String, selfName: String = ""): String = read(reason, text, selfName).text

    /** [message] is one of [TURNS] (it may open with the marker). */
    fun mayCarry(message: UIMessage): Boolean = mayCarry(message.annotations)

    /** A message with these [annotations] is one of [TURNS]. */
    fun mayCarry(annotations: List<UIMessageAnnotation>): Boolean =
        annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().firstOrNull()?.reason in TURN_WIRES

    /**
     * [message] as it is stored when its turn opened with [marker]: its first words without the
     * marker, and its turn recording the earlier view; with [viewOnly], the view itself as its words
     * and nothing recorded. Unchanged when [marker] is null or this message does not open with one
     * (another message of the same turn).
     */
    fun stamped(message: UIMessage, marker: Marker?, selfName: String = "", viewOnly: Boolean = false): UIMessage {
        if (marker == null) return message
        val index = message.parts.indexOfFirst { it is UIMessagePart.Text && it.text.isNotBlank() }
        if (index < 0) return message
        val part = message.parts[index] as UIMessagePart.Text
        val own = parse(part.text, selfName) ?: return message
        val words = if (viewOnly) afterMarker(part.text, selfName) else own.answer
        return message.copy(
            parts = message.parts.toMutableList().also { it[index] = part.copy(text = words) },
            annotations = message.annotations.map {
                if (it is UIMessageAnnotation.RoomTurn && !viewOnly) it.copy(changedFrom = marker.view) else it
            },
        )
    }

    /**
     * [member]'s first answer in the round [anchorId] opened (not one of its [TURNS]): where a
     * react-round change goes when its own reply does not carry it. Null when it had none.
     */
    fun firstAnswer(messages: List<UIMessage>, anchorId: Uuid?, member: Uuid, hostId: Uuid): UIMessage? {
        val round = RoomIndependence.rounds(messages).lastOrNull { it.anchor.id == anchorId } ?: return null
        return replies(round.replies, hostId).firstOrNull { (it.speakerId ?: hostId) == member && roomReasonOf(it) !in TURN_WIRES }
    }

    /** [message], a first answer, marked as the one its member changed its mind from later in the round. */
    fun changedLater(message: UIMessage): UIMessage = message.copy(
        annotations = message.annotations.map { if (it is UIMessageAnnotation.RoomTurn) it.copy(changedLater = true) else it },
    )

    /**
     * A changed mind on screen. [messageId] carries the line: the reply that said CHANGED, or for a
     * 👍 alone the member's earlier reply in the round. [firstId] is that earlier reply (null when
     * it had none), [newId] the reply with its new answer (null for a 👍 alone), [agreedWith] the
     * reply the 👍 is on. [anchorId] is the round it changed in; [heardOut] its round answered a
     * dissenter's case, so the round being heard out counts as its own.
     */
    data class Mark(
        val messageId: Uuid,
        val member: Uuid,
        val was: String?,
        val firstId: Uuid?,
        val newId: Uuid?,
        val agreedWith: Uuid?,
        val anchorId: Uuid,
        val heardOut: Boolean,
    )

    /** Every changed mind in [messages], by the reply that carries its line. */
    fun marks(messages: List<UIMessage>, hostId: Uuid): Map<Uuid, Mark> {
        val rounds = RoomIndependence.rounds(messages)
        val out = LinkedHashMap<Uuid, Mark>()
        rounds.forEachIndexed { index, round ->
            val replies = replies(round.replies, hostId)
            if (replies.isEmpty()) return@forEachIndexed
            val heard = RoomProjection.hearOutFor(round.anchor)
            val before = if (heard != null) rounds.getOrNull(index - 1)?.let { replies(it.replies, hostId) }.orEmpty() else emptyList()
            fun speaker(message: UIMessage) = message.speakerId ?: hostId
            // Its first answer: in a hearing, in the round heard out; else earlier in this round.
            fun firstOf(member: Uuid, until: UIMessage): UIMessage? =
                (if (heard != null) before else replies.takeWhile { it.id != until.id }).firstOrNull { speaker(it) == member }
            val agreements = RoomIndependence.agreeing(replies, hostId)
            replies.forEach { reply ->
                val turn = turnOf(reply) ?: return@forEach
                val member = speaker(reply)
                // A react-round change whose own reply does not carry it: its blind answer does.
                if (turn.changedLater == true) {
                    val now = replies.dropWhile { it.id != reply.id }.drop(1)
                        .firstOrNull { speaker(it) == member && roomReasonOf(it) in TURN_WIRES }
                    val agreed = if (now == null) agreements.firstOrNull { it.from == member }?.message else null
                    out.putIfAbsent(reply.id, Mark(reply.id, member, wasOf(reply), reply.id, now?.id, agreed?.id, round.anchor.id, heard != null))
                    return@forEach
                }
                val view = turn.changedFrom ?: return@forEach
                if (turn.reason !in TURN_WIRES) return@forEach
                val first = firstOf(member, reply)
                val was = view.takeIf { it.isNotBlank() }?.let(::short) ?: first?.let(::wasOf)
                out.putIfAbsent(reply.id, Mark(reply.id, member, was, first?.id, reply.id, null, round.anchor.id, heard != null))
            }
            val lead = speaker(replies.first())
            agreements.forEach { (target, from, with, _) ->
                // The host conceding a push back, or a member the dissenter's case convinced.
                val concedes = heard == null && from == lead && RoomDissent.stanceOf(target) == RoomDissent.PUSH_BACK
                val convinced = heard != null && with == heard && roomReasonOf(target) == RoomProjection.HEAR_OUT_REASON &&
                    before.none { speaker(it) == from && RoomDissent.stanceOf(it) == RoomDissent.PUSH_BACK }
                if (!concedes && !convinced) return@forEach
                val first = firstOf(from, target) ?: return@forEach
                out.putIfAbsent(first.id, Mark(first.id, from, wasOf(first), first.id, null, target.id, round.anchor.id, heard != null))
            }
        }
        return out
    }

    /** A reply's view in a few words: its stored gist, else its first sentence, at most [WAS_MAX]. */
    fun wasOf(message: UIMessage): String? {
        turnOf(message)?.gist?.takeIf { it.isNotBlank() }?.let { return short(it) }
        val line = message.toText().lineSequence()
            .map { it.replace("**", "").replace("__", "").replace("`", "").trim().trimStart('#', '>', '-', '*', ' ') }
            .firstOrNull { it.isNotBlank() } ?: return null
        val end = SENTENCE_END.find(line)
        return short(if (end != null) line.substring(0, end.range.last + 1) else line)
    }

    /** A colleague's reply in the round, as the call reads it. */
    data class Colleague(val member: Uuid, val name: String, val text: String)

    /**
     * What the call reads: [first] the member's first answer (else its earlier view), [now] its new
     * answer (null for a 👍 alone, with [agreedWith] the name it agreed with), and the colleagues'
     * replies in that round.
     */
    data class Context(
        val member: Uuid,
        val name: String,
        val first: String,
        val now: String?,
        val agreedWith: String?,
        val colleagues: List<Colleague>,
    )

    /** The call's input for [mark]; null when there is no first answer to show at all. */
    fun context(messages: List<UIMessage>, hostId: Uuid, mark: Mark, names: Map<Uuid, String>): Context? {
        val rounds = RoomIndependence.rounds(messages)
        val at = rounds.indexOfFirst { it.anchor.id == mark.anchorId }
        if (at < 0) return null
        val span = buildList {
            if (mark.heardOut) rounds.getOrNull(at - 1)?.let { addAll(replies(it.replies, hostId)) }
            val these = replies(rounds[at].replies, hostId)
            addAll(if (mark.newId != null) these.takeWhile { it.id != mark.newId } else these)
        }
        val byId = messages.associateBy { it.id }
        val first = mark.firstId?.let(byId::get)?.toText()?.takeIf { it.isNotBlank() } ?: mark.was ?: return null
        fun nameOf(member: Uuid) = names[member]?.takeIf { it.isNotBlank() } ?: RoomProjection.UNKNOWN_MEMBER
        return Context(
            member = mark.member,
            name = nameOf(mark.member),
            first = first,
            now = mark.newId?.let(byId::get)?.toText(),
            agreedWith = mark.agreedWith?.let(byId::get)?.let { nameOf(it.speakerId ?: hostId) },
            colleagues = span.filter { (it.speakerId ?: hostId) != mark.member }.map { message ->
                val member = message.speakerId ?: hostId
                Colleague(member, nameOf(member), message.toText())
            },
        )
    }

    /** The one fast call: the label and the colleague's sentence, in two strict lines. */
    fun prompt(context: Context): String = buildString {
        val name = context.name
        append("$name is one of the AI agents in a group chat. After reading the colleagues' replies, $name changed their mind. Say what changed it.\n\n")
        append("$name's first answer:\n").append(context.first.take(TEXT_MAX)).append("\n\n")
        if (context.now != null) {
            append("$name's new answer:\n").append(context.now.take(TEXT_MAX)).append("\n\n")
        } else {
            append("$name answered only with a 👍 on ").append(context.agreedWith ?: "a colleague").append("'s reply.\n\n")
        }
        append("What the colleagues wrote:\n")
        context.colleagues.takeLast(COLLEAGUES_MAX).forEach { colleague ->
            append("<msg from=\"").append(colleague.name).append("\">\n").append(colleague.text.take(TEXT_MAX)).append("\n</msg>\n")
        }
        append("\nUse \"new fact\" when a colleague gave a fact, number or reason $name did not have; ")
        append("\"majority\" when there was no new reason and $name went along with the others.\n")
        append("Answer with exactly these two lines and nothing else:\n")
        append("LABEL: new fact\n(or LABEL: majority)\n")
        append("SENTENCE: <the one sentence from a colleague's message above that moved $name, copied word for word> — <that colleague's name>")
    }

    /** What moved it: [label] ([NEW_FACT] or [MAJORITY]), and the colleague's sentence [quote] by [by]. */
    data class Explanation(val label: String?, val quote: String?, val by: Uuid?)

    /**
     * The call's answer read strictly: an unknown label is none, and the sentence is kept only when
     * it has at least [QUOTE_MIN_WORDS] words and is word for word (whitespace aside) in that named
     * colleague's reply. Null when neither.
     */
    fun parseExplanation(raw: String, colleagues: List<Colleague>): Explanation? {
        val label = LABEL_LINE.find(raw)?.groupValues?.get(1)?.let(::labelOf)
        val quoted = SENTENCE_AT.find(raw)?.let { at ->
            val after = raw.substring(at.range.last + 1)
            val value = flat(after.substring(0, LABEL_LINE.find(after)?.range?.first ?: after.length))
            val split = BY.findAll(value).lastOrNull() ?: return@let null
            val sentence = value.substring(0, split.range.first).trim { it.isWhitespace() || it in QUOTES || it == '*' || it == '_' }
            val name = value.substring(split.range.last + 1).trim { it.isWhitespace() || it in QUOTES || it in "*_@.。" }
            val who = colleagues.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: return@let null
            val said = WORD.findAll(sentence).count() >= QUOTE_MIN_WORDS &&
                colleagues.any { it.member == who.member && sentence in flat(it.text) }
            if (said) sentence to who.member else null
        }
        if (label == null && quoted == null) return null
        return Explanation(label, quoted?.first, quoted?.second)
    }

    /** [message] keeping what the call found; unchanged when it has no turn to keep it on. */
    fun explained(message: UIMessage, explanation: Explanation): UIMessage {
        if (message.annotations.none { it is UIMessageAnnotation.RoomTurn }) return message
        return message.copy(
            annotations = message.annotations.map {
                if (it is UIMessageAnnotation.RoomTurn) {
                    it.copy(changeLabel = explanation.label, changeQuote = explanation.quote, changeBy = explanation.by?.toString())
                } else {
                    it
                }
            },
        )
    }

    /** What the call found for [message], once kept; null before (or when it found nothing). */
    fun explanationOf(message: UIMessage): Explanation? = turnOf(message)
        ?.takeIf { it.changeLabel != null || it.changeQuote != null }
        ?.let { Explanation(it.changeLabel, it.changeQuote, it.changeBy?.let(::roomMemberId)) }

    private fun labelOf(value: String): String? =
        when (value.lowercase().trim { it.isWhitespace() || it in "*_\"'`.。" }.replace(Regex("[\\s_-]+"), " ")) {
            "new fact" -> NEW_FACT
            "majority" -> MAJORITY
            else -> null
        }

    /** The replies of a round that show, whispers aside. */
    private fun replies(round: List<UIMessage>, hostId: Uuid): List<UIMessage> =
        roomShownReplies(round).filter { RoomProjection.whisperFor(it, hostId) == null }

    private fun turnOf(message: UIMessage): UIMessageAnnotation.RoomTurn? =
        message.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().firstOrNull()

    /** [text] without the speaker's own leaked label in front ("Vera: …", "[Vera] …"). */
    private fun unlabelled(text: String, selfName: String): String =
        if (selfName.isBlank()) text else RoomText.stripSpeakerPrefix(text, selfName)

    /** Everything after the marker, as written; [text] itself when there is none. */
    private fun afterMarker(text: String, selfName: String): String {
        val body = unlabelled(text, selfName)
        val match = MARKER.find(body) ?: return text
        return body.substring(match.range.last + 1).trimStart()
    }

    private fun cleanView(view: String): String {
        var out = flat(view)
        repeat(2) {
            out = out.trim { it.isWhitespace() || it == '*' || it == '_' || it in QUOTES }
                .trimEnd { it.isWhitespace() || it in ",.;:，。；：" }
        }
        return short(out)
    }

    private fun short(text: String): String {
        val one = flat(text)
        return if (one.length <= WAS_MAX) one else one.take(WAS_MAX - 1).trimEnd() + "…"
    }

    private fun flat(text: String): String = text.replace(WHITESPACE, " ").trim()
}

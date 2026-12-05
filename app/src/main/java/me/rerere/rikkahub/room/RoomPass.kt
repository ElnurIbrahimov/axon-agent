package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/**
 * audit/rooms P3 - silence as a recorded outcome.
 *
 * A wake that says nothing must be distinguishable from a wake that never happened, so it is
 * written to the transcript as a marker: an assistant message with no text parts and
 * [STOP_REASON] on its `stopReason`. Three consumers depend on that shape:
 *
 *  - [RoomProjection] drops it, so the next speaker does not read a wall of blanks (and does
 *    not start filling them with chatter);
 *  - the UI (P4) renders it as a collapsed "Writer passed" chip instead of an empty bubble;
 *  - the round strip can report "3 agents - 2 spoke - 1 passed" without re-deriving anything.
 *
 * A model cannot emit an empty message on purpose in most APIs, so the rules offer a word
 * (`PASS`), but only on wakes where silence is a fair answer: a member the owner addressed is never
 * offered it, so its "Pass." stays an answer. See [classify].
 */
object RoomPass {

    /** Marked on the assistant message that recorded a pass. Never sent to a provider. */
    const val STOP_REASON = "room_passed"

    /**
     * Marked on the assistant message that records a FAILED call.
     *
     * A wake whose model call errored produced no transcript message, and the runner read "no
     * message" as "said nothing" - so the round strip reported "1 passed" for a 500, and the
     * member was never woken again in that round. The failure is now an outcome of its own.
     */
    const val FAILED_STOP_REASON = "room_failed"

    /**
     * [me.rerere.ai.ui.Reaction.kind] of a member that passed on the owner's message in a room
     * where everyone answers at once (no marker is written there): the history still shows it was
     * there ("(Vera passed)"), the chat shows nothing.
     */
    const val REACTION_KIND = "pass"

    /** The previous rules' silence token, still honoured on every wake. */
    const val SILENT_SENTINEL = "<silent/>"

    /** A passed turn's verdict. */
    sealed interface Verdict {
        /** An answer: post it. */
        data object Speech : Verdict

        /** Nothing to add. */
        data object Silent : Verdict

        /** Nothing for now, but a different take worth one line ("PASS: museum is closed Mondays"). */
        data class RaisedHand(val gist: String) : Verdict
    }

    /** The marker message for [member]: no content, attributable, and dropped from projection. */
    fun marker(member: Uuid): UIMessage = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = emptyList(),
        speakerId = member,
        stopReason = STOP_REASON,
    )

    fun isMarker(message: UIMessage): Boolean =
        message.role == MessageRole.ASSISTANT && message.stopReason == STOP_REASON

    /** The marker for a turn that failed; see [FAILED_STOP_REASON]. */
    fun failureMarker(member: Uuid): UIMessage = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = emptyList(),
        speakerId = member,
        stopReason = FAILED_STOP_REASON,
    )

    fun isFailure(message: UIMessage): Boolean =
        message.role == MessageRole.ASSISTANT && message.stopReason == FAILED_STOP_REASON

    /** True for any room marker: contentless bookkeeping that must never reach a provider. */
    fun isDropped(message: UIMessage): Boolean = isMarker(message) || isFailure(message)

    /** True when [text] is the old `<silent/>` token (decoration around it tolerated). */
    fun isSentinelText(text: String): Boolean =
        undecorate(text).equals(SILENT_SENTINEL, ignoreCase = true)

    /**
     * What a member's finished text means.
     *
     * @param selfName the member's own name: a leaked "Rex:" / "[Rex]" in front is ignored.
     * @param passOffered whether this wake allowed `PASS` ([RoomWake.passOffered]).
     *
     * With PASS offered: `PASS` (decorated, with closing punctuation) is silence; `PASS` followed
     * by one short line (`PASS: …`, `PASS — …`, or a second line) is a raised hand; more than
     * [MAX_GIST_SOURCE] characters after it is an answer. Without it, only an uppercase `PASS`,
     * bare or with closing punctuation ("PASS."), is silence: "Pass." to a real question is an answer.
     */
    fun classify(text: String, selfName: String = "", passOffered: Boolean): Verdict {
        var body = text.trim()
        if (selfName.isNotBlank()) {
            val name = Regex.escape(selfName.trim())
            body = body.replaceFirst(Regex("""^(?:\[\s*$name\s*]|$name\s*[:：]|<msg from="$name">)\s*""", RegexOption.IGNORE_CASE), "")
        }
        body = undecorate(body).trim()
        if (body.isEmpty()) return Verdict.Silent
        if (body.equals(SILENT_SENTINEL, ignoreCase = true)) return Verdict.Silent
        if (!passOffered) {
            return if (body == "PASS" || UPPER_PASS.matches(body)) Verdict.Silent else Verdict.Speech
        }
        val firstLine = body.substringBefore('\n').trim()
        val rest = body.substringAfter('\n', "").trim()
        if (BARE_PASS.matches(firstLine) || firstLine.equals("skip", ignoreCase = true)) {
            return when {
                rest.isEmpty() -> Verdict.Silent
                rest.length <= MAX_GIST_SOURCE -> Verdict.RaisedHand(gist(rest))
                else -> Verdict.Speech
            }
        }
        PASS_WITH_NOTE.matchEntire(firstLine)?.let { match ->
            val note = (match.groupValues[1] + " " + rest).trim()
            return if (note.length <= MAX_GIST_SOURCE) Verdict.RaisedHand(gist(note)) else Verdict.Speech
        }
        return Verdict.Speech
    }

    /**
     * A host that answered PASS with nobody else due to speak ([RoomWake.othersDue] false): the
     * wake it answers again with, told nobody else will answer. Null for any other wake, and for
     * that second try itself.
     */
    fun answerAlone(wake: RoomWake): RoomWake? =
        wake.takeIf { it.reason == WakeReason.HOST && !it.othersDue && !it.passedAlone }?.copy(passedAlone = true)

    /** One line for the roster: no mentions (a gist must never hand off), no tags, at most 140 chars. */
    fun gist(text: String): String {
        val flat = text.replace("@", "")
            .replace(Regex("<[^>]*>"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (flat.length <= GIST_MAX) return flat
        val cut = flat.take(GIST_MAX)
        val space = cut.lastIndexOf(' ')
        return (if (space > GIST_MAX / 2) cut.take(space) else cut).trimEnd() + "…"
    }

    private fun undecorate(text: String): String {
        var s = text.trim().trim('"', '\'', '*', '`', '_', '~', '“', '”', '«', '»').trim()
        s = s.removePrefix(">").trim()
        s = s.replaceFirst(Regex("^[-•]\\s+"), "")
        if (s.length > 2 && ((s.startsWith('[') && s.endsWith(']')) || (s.startsWith('(') && s.endsWith(')')))) {
            s = s.substring(1, s.length - 1).trim()
        }
        return s.trim('"', '\'', '*', '`', '_', '~').trim()
    }

    private val BARE_PASS = Regex("""(?i)pass[.!…]*""")

    /** Case-sensitive: "Pass." from someone he asked stays an answer. */
    private val UPPER_PASS = Regex("""PASS[.!…]+""")
    private val PASS_WITH_NOTE = Regex("""(?i)pass\s*(?:[:：\-–—]|\()\s*(.+?)\)?""")
    private const val MAX_GIST_SOURCE = 300
    private const val GIST_MAX = 140

    /**
     * Whether the turn that just finished counts as a pass.
     *
     * Nothing produced at all is a pass; tool activity is never a pass (the agent did work even
     * if it said nothing about it); otherwise [classify] decides on the text.
     */
    fun isPass(produced: List<UIMessage>, passOffered: Boolean = false, selfName: String = ""): Boolean {
        val spoken = produced.filterNot(::isDropped)
        if (spoken.isEmpty()) return true
        if (spoken.any { message -> message.parts.any { it is UIMessagePart.Tool } }) return false
        val text = spoken
            .filter { it.role == MessageRole.ASSISTANT }
            .joinToString("\n") { it.toText() }
            .trim()
        return classify(text, selfName, passOffered) != Verdict.Speech
    }
}

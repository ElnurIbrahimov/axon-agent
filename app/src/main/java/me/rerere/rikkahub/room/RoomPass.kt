package me.rerere.rikkahub.room

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/**
 * Silence as a recorded outcome.
 *
 * A wake that says nothing must be distinguishable from a wake that never happened. Older rounds
 * wrote it to the transcript as a marker: an assistant message with no text parts and
 * [STOP_REASON] on its `stopReason` (a regenerated reply that stays quiet still becomes one).
 * [RoomProjection] reads a marker as "(Rex passed)" and the chat draws it as a collapsed chip; a
 * round today keeps a pass as a [REACTION_KIND] reaction on the owner's message instead.
 *
 * A model cannot emit an empty message on purpose in most APIs, so every room turn offers the
 * [ROOM_PASS_TOOL] tool (optionally with an emoji to react instead), read by [call]. The word
 * (`PASS`) stays as a safety net for models that write it instead ([isSilence]): a member the
 * owner addressed is never asked to stay quiet, so its "Pass." stays an answer.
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
     * [me.rerere.ai.ui.Reaction.kind] of a member that passed on the owner's message (no marker is
     * written for a round's turn): the history still shows it was there ("(Vera passed)"), the
     * chat shows nothing.
     */
    const val REACTION_KIND = "pass"

    /** The previous rules' silence token, still honoured on every wake. */
    const val SILENT_SENTINEL = "<silent/>"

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

    /** A turn's [ROOM_PASS_TOOL] call: [emoji] is the reaction it asked for, null for a plain pass. */
    data class Call(val emoji: String? = null)

    /** Whether [part] is a call of the [ROOM_PASS_TOOL] tool. */
    fun isPassTool(part: UIMessagePart): Boolean = part is UIMessagePart.Tool && part.toolName == ROOM_PASS_TOOL

    /**
     * The [ROOM_PASS_TOOL] call among a turn's [produced] messages, or null when it made none. Its
     * `react` argument is the reaction when it holds one to three emoji (the first is kept);
     * anything else there leaves a plain pass.
     */
    fun call(produced: List<UIMessage>): Call? {
        val part = produced.asSequence()
            .filter { it.role == MessageRole.ASSISTANT }
            .flatMap { it.parts.asSequence() }
            .filterIsInstance<UIMessagePart.Tool>()
            .lastOrNull { it.toolName == ROOM_PASS_TOOL }
            ?: return null
        val react = ((part.inputAsJson() as? JsonObject)?.get("react") as? JsonPrimitive)
            ?.takeIf { it.isString }?.content.orEmpty()
        return Call(emoji = EmojiText.onlyEmoji(react)?.first())
    }

    /**
     * Whether a member's finished text says nothing: the word written instead of a
     * [ROOM_PASS_TOOL] call.
     *
     * @param selfName the member's own name: a leaked "Rex:" / "[Rex]" in front is ignored.
     * @param passOffered whether this wake may stay quiet ([RoomWake.passOffered]).
     *
     * Empty text and the old `<silent/>` token are silence on any wake. Where the wake may stay
     * quiet: a reply that is only the word, in any case and with closing punctuation ("Pass.",
     * decorated or not), is silence, and so is an uppercase `PASS` with one short line after it
     * (`PASS: …`, `PASS — …`, or a second line; the older raised hand). More than [MAX_NOTE]
     * characters after it is an answer, and "Pass - I'd rather not say" and "Skip" are someone
     * talking. Elsewhere only an uppercase `PASS`, bare or with closing punctuation ("PASS."), is
     * silence: "Pass." to a real question is an answer.
     */
    fun isSilence(text: String, selfName: String = "", passOffered: Boolean): Boolean {
        var body = text.trim()
        if (selfName.isNotBlank()) {
            val name = Regex.escape(selfName.trim())
            body = body.replaceFirst(Regex("""^(?:\[\s*$name\s*]|$name\s*[:：]|<msg from="$name">)\s*""", RegexOption.IGNORE_CASE), "")
        }
        body = undecorate(body).trim()
        if (body.isEmpty() || body.equals(SILENT_SENTINEL, ignoreCase = true)) return true
        if (!passOffered) return UPPER_PASS.matches(body)
        if (BARE_PASS.matches(body)) return true
        val firstLine = body.substringBefore('\n').trim()
        val rest = body.substringAfter('\n', "").trim()
        if (UPPER_PASS.matches(firstLine)) return rest.length <= MAX_NOTE
        val note = PASS_WITH_NOTE.matchEntire(firstLine) ?: return false
        return (note.groupValues[1] + " " + rest).trim().length <= MAX_NOTE
    }

    /**
     * A host that stayed quiet with nobody else due to speak ([RoomWake.othersDue] false): the wake
     * it answers again with, told nobody else will answer. Null for any other wake, and for that
     * second try itself.
     */
    fun answerAlone(wake: RoomWake): RoomWake? =
        wake.takeIf { it.reason == WakeReason.HOST && !it.othersDue && !it.passedAlone }?.copy(passedAlone = true)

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

    /** Case-sensitive: "Pass." from someone he asked stays an answer, and so does "Pass - …". */
    private val UPPER_PASS = Regex("""PASS[.!…]*""")
    private val PASS_WITH_NOTE = Regex("""PASS\s*(?:[:：\-–—]|\()\s*(.+?)\)?""")
    private const val MAX_NOTE = 300
}

package me.rerere.rikkahub.room

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.math.roundToLong
import kotlin.uuid.Uuid

/** Where one member's turn stands. */
enum class MemberState { QUEUED, THINKING, TOOL, WRITING, PASSED, REACTED, DONE, FAILED, NEEDS_YOU, STOPPED }

data class MemberPresence(
    val state: MemberState,
    /** While [MemberState.TOOL]: the tool's name. */
    val toolName: String? = null,
    /** The member's messages written this round (visible ones). */
    val messageIds: List<Uuid> = emptyList(),
    val sinceMs: Long = 0,
) {
    val live: Boolean get() = state == MemberState.THINKING || state == MemberState.TOOL || state == MemberState.WRITING
}

/**
 * Where the round is. [PICKING]: the owner's message landed and a quick check is choosing who
 * answers; nobody has started yet ("Picking who answers…").
 */
enum class RoundPhase { IDLE, PICKING, WAVE, HOPS, ENDED }

/**
 * What a room is doing right now, per member: the roster strip, the live line, the list's
 * spinners, the To-line and the floating orb all read this one value.
 */
data class RoomPresence(
    val anchorId: Uuid? = null,
    val members: Map<Uuid, MemberPresence> = emptyMap(),
    val phase: RoundPhase = RoundPhase.IDLE,
    val hopsUsed: Int = 0,
    val hopBudget: Int = RoomConfig.MAX_HOPS,
    /** Hand-offs ran out with more asked for: "Let them continue / Stop here". */
    val continueOffer: Boolean = false,
    /** Today's budget stopped the round from doing more. */
    val budgetStop: Boolean = false,
    /** He tapped "Everyone, just this once"; the next round takes it. */
    val allowedOnce: Boolean = false,
    val startedAtMs: Long = 0,
    /** Replies typing in right now: shown whole at the end of their turn, they come out at reading pace ([RoomVisibility.typeInMs]). */
    val typingIn: Set<Uuid> = emptySet(),
) {
    val active: Boolean get() = phase == RoundPhase.PICKING || phase == RoundPhase.WAVE || phase == RoundPhase.HOPS

    /** Messages still being written (each shows its own live header). */
    val streamingMessageIds: Set<Uuid>
        get() = members.values.filter { it.live }.flatMap { it.messageIds }.toSet()

    /** Members working with nothing visible yet (the list shows them as header-only rows). */
    val pendingMembers: List<Uuid>
        get() = members.filter { (_, p) -> p.live && p.messageIds.isEmpty() || p.state == MemberState.QUEUED }.keys.toList()

    val needsYou: Boolean get() = members.values.any { it.state == MemberState.NEEDS_YOU }

    fun with(member: Uuid, update: (MemberPresence?) -> MemberPresence): RoomPresence =
        copy(members = members + (member to update(members[member])))

    companion object {
        val EMPTY = RoomPresence()
    }
}

/** What a member's own messages show so far: passes and reactions stay hidden until they are not. */
object RoomVisibility {

    /** Characters held back before a reply appears, so a pure PASS never flashes on screen. */
    const val HOLD_CHARS = 16

    /** Heads that may still turn into a pass or a reaction; each counts only as a whole word ("Passport" shows). */
    private val HIDDEN_HEADS = listOf("PASS", "<SILENT", "REACT")

    /**
     * Visible while streaming: a tool call (not [ROOM_PASS_TOOL]: staying quiet never shows), or
     * text past the hold that is not a pass/react.
     */
    fun visibleWhileStreaming(message: UIMessage): Boolean =
        message.parts.any { it is UIMessagePart.Tool && !RoomPass.isPassTool(it) } || wordsShow(message)

    /** Its text is past the hold and is not a pass or a reaction (a turn's "CHANGED: …" opening aside). */
    private fun wordsShow(message: UIMessage): Boolean {
        val raw = message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        val text = (if (RoomMindChange.mayCarry(message)) RoomMindChange.withoutMarker(raw) else raw).trim()
        if (text.length < HOLD_CHARS) return false
        val head = text.take(HOLD_CHARS).trimStart('*', '_', '`', '"', '\'', '>', ' ', '[', '(').uppercase()
        return HIDDEN_HEADS.none { word -> head.startsWith(word) && head.getOrNull(word.length)?.isLetter() != true }
    }

    /**
     * Whether a member's thinking shows while it streams, as in a 1:1 chat: one answering him
     * (the host, a member he named or replied to). Never one that may pass: its thinking would
     * show, then vanish with the pass.
     */
    fun showsThinking(reason: WakeReason): Boolean = !reason.offersPass

    /** Shorter than this a reply shows whole: a word or two do not type. */
    const val TYPE_IN_MIN_CHARS = 12

    /** The quickest type-in, for a sentence or less. */
    const val TYPE_IN_MIN_MS = 600L

    /** The longest type-in, however long the reply. */
    const val TYPE_IN_MAX_MS = 1_200L

    /** Up to this many characters a reply takes [TYPE_IN_MIN_MS]; from [TYPE_IN_LONG_CHARS], [TYPE_IN_MAX_MS]. */
    private const val TYPE_IN_SHORT_CHARS = 60
    private const val TYPE_IN_LONG_CHARS = 800

    /**
     * How long a reply of [chars] characters takes to type in when it is shown whole at the end
     * of its turn (its words were held back while it might still pass): 0.6 s for a sentence,
     * growing with its length to 1.2 s. 0 = it appears whole: a word or two, or with system
     * animations off ([reducedMotion]).
     */
    fun typeInMs(chars: Int, reducedMotion: Boolean = false): Long {
        if (reducedMotion || chars < TYPE_IN_MIN_CHARS) return 0L
        val along = ((chars - TYPE_IN_SHORT_CHARS).toDouble() / (TYPE_IN_LONG_CHARS - TYPE_IN_SHORT_CHARS)).coerceIn(0.0, 1.0)
        return TYPE_IN_MIN_MS + ((TYPE_IN_MAX_MS - TYPE_IN_MIN_MS) * along).roundToLong()
    }

    /**
     * [message] with only its thinking, while its words are still held back ([HOLD_CHARS]); null
     * when it has no thinking to show yet. A [ROOM_PASS_TOOL] call stays out too: a host that
     * thought and then stayed quiet keeps a thinking card, never a card for the call.
     */
    fun thinkingOnly(message: UIMessage): UIMessage? {
        if (message.parts.none { it is UIMessagePart.Reasoning && it.reasoning.isNotBlank() }) return null
        return message.copy(parts = message.parts.filterNot { it is UIMessagePart.Text || RoomPass.isPassTool(it) })
    }

    /**
     * The member's phase from its newest message. Writing only once its words are past the hold
     * and are not a pass or a reaction ([wordsShow]): a PASS, an emoji or a REACT being written
     * reads as thinking, so "Writing" never shows for a reply that then vanishes. A
     * [ROOM_PASS_TOOL] call reads as thinking too. [mayPass] false (a sub-agent's own card, where
     * nothing is held back): any words at all are writing.
     */
    fun phaseOf(messages: List<UIMessage>, mayPass: Boolean = true): Pair<MemberState, String?> {
        val last = messages.lastOrNull() ?: return MemberState.THINKING to null
        val tail = last.parts.lastOrNull()
        val writing = if (mayPass) wordsShow(last) else last.parts.any { it is UIMessagePart.Text && it.text.isNotBlank() }
        return when {
            tail is UIMessagePart.Tool && !tail.isExecuted && !RoomPass.isPassTool(tail) -> MemberState.TOOL to tail.toolName
            writing -> MemberState.WRITING to null
            else -> MemberState.THINKING to null
        }
    }
}

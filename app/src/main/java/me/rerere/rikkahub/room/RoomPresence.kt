package me.rerere.rikkahub.room

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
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
    /** A raised hand: the one line it held back. */
    val gist: String? = null,
    /** Left out of this round by the room's pick ([RoomSelector]); the owner can still let it in. */
    val skipped: Boolean = false,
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
    /**
     * Members whose reply comes after the one on screen, in the order they will appear: replies
     * already finished and waiting their turn first, then members still writing (or about to
     * read the lead's answer). Replies are shown one at a time, so this is the "up next" row.
     */
    val upNext: List<Uuid> = emptyList(),
    /** The member whose finished reply is shown next as words ([RoomRevealQueue.readyNext]): its face shows a lit rim. */
    val readyNext: Uuid? = null,
    /** Replies typing in right now: shown whole at their turn, they come out at reading pace. */
    val typingIn: Set<Uuid> = emptySet(),
) {
    val active: Boolean get() = phase == RoundPhase.PICKING || phase == RoundPhase.WAVE || phase == RoundPhase.HOPS

    /** Messages still being written (each shows its own live header). */
    val streamingMessageIds: Set<Uuid>
        get() = members.values.filter { it.live }.flatMap { it.messageIds }.toSet()

    /** Members working with nothing visible yet (the list shows them as header-only rows). */
    val pendingMembers: List<Uuid>
        get() = members.filter { (_, p) -> p.live && p.messageIds.isEmpty() || p.state == MemberState.QUEUED }.keys.toList()

    val raisedHands: Map<Uuid, String>
        get() = members.mapNotNull { (id, p) -> p.gist?.takeIf { p.state == MemberState.PASSED }?.let { id to it } }.toMap()

    val needsYou: Boolean get() = members.values.any { it.state == MemberState.NEEDS_YOU }

    /** Members the round left out (the pick, or nothing to add after the lead). */
    val skippedMembers: List<Uuid> get() = members.filter { (_, p) -> p.skipped }.keys.toList()

    fun with(member: Uuid, update: (MemberPresence?) -> MemberPresence): RoomPresence =
        copy(members = members + (member to update(members[member])))

    /**
     * The call after the lead's answer came back: who reacted, who holds a line past the cap (a
     * raised hand) and who sits this one out, all at rest. A member with a line to add is left as
     * it is: its own turn shows it working, and nobody else ever looks busy.
     */
    fun read(after: AfterLead, nowMs: Long): RoomPresence = copy(
        members = members +
            after.reactions.keys.associateWith { MemberPresence(MemberState.REACTED, sinceMs = nowMs) } +
            after.heldBack.mapValues { (_, line) -> MemberPresence(MemberState.PASSED, sinceMs = nowMs, gist = line) } +
            after.quiet.associateWith { MemberPresence(MemberState.PASSED, sinceMs = nowMs, skipped = true) },
    )

    companion object {
        val EMPTY = RoomPresence()
    }
}

/** What a member's own messages show so far: passes and reactions stay hidden until they are not. */
object RoomVisibility {

    /** Characters held back before a reply appears, so a pure PASS never flashes on screen. */
    const val HOLD_CHARS = 16

    private val HIDDEN_HEADS = listOf("PASS", "<SILENT", "REACT", "SKIP")

    /** Visible while streaming: any tool call, or text past the hold that is not a pass/react. */
    fun visibleWhileStreaming(message: UIMessage): Boolean =
        message.parts.any { it is UIMessagePart.Tool } || wordsShow(message)

    /** Its text is past the hold and is not a pass or a reaction (a turn's "CHANGED: …" opening aside). */
    private fun wordsShow(message: UIMessage): Boolean {
        val raw = message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        val text = (if (RoomMindChange.mayCarry(message)) RoomMindChange.withoutMarker(raw) else raw).trim()
        if (text.length < HOLD_CHARS) return false
        val head = text.take(HOLD_CHARS).trimStart('*', '_', '`', '"', '\'', '>', ' ', '[', '(').uppercase()
        return HIDDEN_HEADS.none { head.startsWith(it) }
    }

    /**
     * Whether a member's thinking shows while it streams, as in a 1:1 chat: one answering him on
     * screen live (the host, a member he named or replied to). Never one that may pass: its
     * thinking would show, then vanish with the pass.
     */
    fun showsThinking(stream: RoomRevealQueue.Stream?, reason: WakeReason): Boolean =
        stream == RoomRevealQueue.Stream.LIVE && !reason.offersPass

    /**
     * [message] with only its thinking, while its words are still held back ([HOLD_CHARS]); null
     * when it has no thinking to show yet.
     */
    fun thinkingOnly(message: UIMessage): UIMessage? {
        if (message.parts.none { it is UIMessagePart.Reasoning && it.reasoning.isNotBlank() }) return null
        return message.copy(parts = message.parts.filterNot { it is UIMessagePart.Text })
    }

    /**
     * The member's phase from its newest message. Writing only once its words are past the hold
     * and are not a pass or a reaction ([wordsShow]): a PASS, an emoji or a REACT being written
     * reads as thinking, so "Writing" never shows for a reply that then vanishes. [mayPass] false
     * (a sub-agent's own card, where nothing is held back): any words at all are writing.
     */
    fun phaseOf(messages: List<UIMessage>, mayPass: Boolean = true): Pair<MemberState, String?> {
        val last = messages.lastOrNull() ?: return MemberState.THINKING to null
        val tail = last.parts.lastOrNull()
        val writing = if (mayPass) wordsShow(last) else last.parts.any { it is UIMessagePart.Text && it.text.isNotBlank() }
        return when {
            tail is UIMessagePart.Tool && !tail.isExecuted -> MemberState.TOOL to tail.toolName
            writing -> MemberState.WRITING to null
            else -> MemberState.THINKING to null
        }
    }
}

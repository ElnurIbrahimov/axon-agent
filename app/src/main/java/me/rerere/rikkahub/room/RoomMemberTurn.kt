package me.rerere.rikkahub.room

import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.isEmptyUIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.removeRoomMessages
import me.rerere.rikkahub.data.model.stampFailedById
import me.rerere.rikkahub.data.model.updateRoomMessage
import me.rerere.rikkahub.data.model.upsertRoomMessages
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * One member's turn while other members write into the same room at the same time.
 *
 *  - [shapeInput] decides what the member is given: for a wave, nothing after the owner's message
 *    except its own (independent drafts); always without colleagues' replies that are still being
 *    written or waiting on an approval.
 *  - [apply] writes only the member's OWN messages, by id, and only once they are visible (past
 *    the short hold that keeps a pure PASS from flashing on screen; a host's thinking shows
 *    before that, its words still held back).
 *
 * Pure apart from the [write] it is given, so tests drive several members on one shared state.
 */
class RoomMemberTurn(
    val member: Uuid,
    val wake: RoomWake,
    val kind: Kind,
    /** The owner message the round answers. */
    private val anchorId: Uuid?,
    /** RESUME: the member's parked message, which it continues. */
    ownOpen: Set<Uuid> = emptySet(),
    /** Colleagues' messages still being written or parked. */
    private val excludedNow: () -> Set<Uuid> = { emptySet() },
    /** A compare-and-set write on the live conversation. */
    private val write: ((Conversation) -> Conversation) -> Unit,
    /** Phase, tool name and visible message ids, for the roster. */
    private val onPhase: (MemberState, String?, List<Uuid>) -> Unit = { _, _, _ -> },
    /** Voice, request, hand-offs left: what the member's cue says beyond the reason. */
    val cue: RoomCueExtras = RoomCueExtras(),
    /**
     * Asked when the member's first visible words are ready: true = they stream on screen now;
     * false = the reply is held and shown when its turn ends ([reveal]).
     */
    private val mayShow: () -> Boolean = { true },
    /**
     * Its thinking shows while it streams, as in a 1:1 chat, its first words still held back
     * ([RoomVisibility.showsThinking]: the host).
     */
    private val showsThinking: Boolean = false,
    /**
     * B7 §2.3: a crew task's cue in a one-to-one chat. A 1:1 turn gets no room context, so the cue
     * a room turn carries in its prompt would never reach the request; it rides here instead, as a
     * synthetic user turn at the end of the input (never written: [apply] keeps assistant messages
     * only). Null in a room.
     */
    inlineCue: String? = null,
) {
    enum class Kind { WAVE, HOP, RESUME }

    private val cueMessage: UIMessage? = inlineCue?.takeIf { it.isNotBlank() }?.let { cue ->
        // Marked as the crew's own words: never his typed words or the start of his turn (ShellRisk).
        UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("<context>\n$cue\n</context>")),
            isSynthetic = true,
            appOrigin = me.rerere.rikkahub.data.ai.tools.CrewNotes.CREW_CUE_ORIGIN,
        )
    }

    /** This member's own status line ("Retrying…"), never the room's. */
    val processingStatus = MutableStateFlow<String?>(null)

    @Volatile
    var failure: Throwable? = null

    /**
     * The round retries this turn once if its request is too long for the model before anything
     * was written, so the engine holds that error back; the round shows it if the retry can't run.
     */
    @Volatile
    var overflowRetryPending: Boolean = false

    private val opened: MutableSet<Uuid> = ConcurrentHashMap.newKeySet<Uuid>().apply { addAll(ownOpen) }
    private val shown: MutableSet<Uuid> = ConcurrentHashMap.newKeySet<Uuid>().apply { addAll(ownOpen) }

    /** On screen with only their thinking, their words still held back. */
    private val thinking: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var foreign: Set<Uuid> = emptySet()

    @Volatile
    private var latest: List<UIMessage> = emptyList()

    /** What the member's request is built from. */
    fun shapeInput(view: List<UIMessage>): List<UIMessage> {
        val cut = if (kind == Kind.WAVE && anchorId != null) view.indexOfFirst { it.id == anchorId } else -1
        val excluded = excludedNow()
        val mine = view.filter { it.id in opened }
        val rest = view.filterIndexed { index, message ->
            message.id !in opened && message.id !in excluded && !(cut >= 0 && index > cut) &&
                // A colleague's call still waiting (pending, or approved but not run) is theirs:
                // at the end of this member's input the loop would stop on it, or run it.
                !(message.role == MessageRole.ASSISTANT && message.parts.any { it is UIMessagePart.Tool && !it.isExecuted })
        }
        foreign = rest.mapTo(HashSet()) { it.id }
        // The cue goes before the member's own messages: a turn carrying on its own message must end with it.
        return rest + listOfNotNull(cueMessage) + mine
    }

    /**
     * Whether its request carried [messageId] (a colleague's reply): it read it before writing. A
     * blind draft never carries this round's replies, nor does a turn that began while the reply
     * was still being written or waiting to show.
     */
    fun read(messageId: Uuid): Boolean = messageId in foreign

    /** The member's own messages in what the loop emitted. */
    fun own(emitted: List<UIMessage>): List<UIMessage> = emitted.filter { message ->
        message.role == MessageRole.ASSISTANT && !message.isSynthetic && message.id !in foreign &&
            (message.speakerId == null || message.speakerId == member)
    }.map { if (it.speakerId == null) it.copy(speakerId = member) else it }

    private val applyLock = Any()

    /** Takes what the loop emitted; writes the member's visible messages. */
    fun apply(emitted: List<UIMessage>): Unit = synchronized(applyLock) {
        val own = own(emitted)
        latest = own
        opened += own.map { it.id }
        val whole = own.filter { it.id in shown || RoomVisibility.visibleWhileStreaming(it) }.mapTo(HashSet()) { it.id }
        // Before its words pass the hold, a host shows its thinking alone (so a pass never flashes).
        val visible = own.mapNotNull { message ->
            when {
                message.id in whole -> message
                showsThinking -> RoomVisibility.thinkingOnly(message)
                else -> null
            }
        }
        // New words for the screen: shown now only while this member may stream; otherwise they
        // wait for the end of the turn.
        val onScreen = shownIds()
        val writable = if (visible.any { it.id !in onScreen } && !mayShow()) visible.filter { it.id in onScreen } else visible
        writable.forEach { message ->
            if (message.id in whole) {
                shown += message.id
                thinking -= message.id
            } else {
                thinking += message.id
            }
        }
        if (writable.isNotEmpty()) write { it.upsertRoomMessages(writable) }
        val (state, tool) = RoomVisibility.phaseOf(own)
        onPhase(state, tool, shownIds().toList())
    }

    /** The member's messages as last emitted (visible or not). */
    fun ownMessages(): List<UIMessage> = latest

    /** Everything this member wrote this turn, shown or not. */
    fun ownIds(): Set<Uuid> = opened.toSet()

    /** The ids already on screen, whole or with only their thinking. */
    fun shownIds(): Set<Uuid> = shown + thinking

    /** Some of its words are on screen (not only its thinking): a correction no longer drops it. */
    fun wordsShown(): Boolean = shown.isNotEmpty()

    /** Its messages whose words are not on screen yet: shown at its turn, they type in. */
    fun heldIds(): List<Uuid> = latest.filter { it.id !in shown }.map { it.id }

    /**
     * Writes the member's messages now regardless of the hold (a short answer, a held reply, at
     * the end of the turn), in ONE write: [edit] changes each message on its way in (a repeat
     * arrives already folded, so it never flashes as a bubble) and [then] adds to the same write
     * (the "agrees" reaction on the reply it repeats). Messages already on screen keep the
     * conversation's own copy (it may carry a stop or failure mark) and get only [edit].
     */
    fun reveal(edit: (UIMessage) -> UIMessage = { it }, then: (Conversation) -> Conversation = { it }): Unit = synchronized(applyLock) {
        val own = latest
        val already = own.filter { it.id in shown }.map { it.id }
        // The turn is over: reasoning a held reply never closed on screen is closed here. A
        // message that showed only its thinking gets its words now.
        val fresh = own.filter { it.id !in shown }.map { edit(it.finishReasoning()) }
        shown += own.map { it.id }
        thinking.clear()
        write { current ->
            var next = current.upsertRoomMessages(fresh)
            already.forEach { id -> next = next.updateRoomMessage(id, edit) }
            then(next)
        }
    }

    /**
     * The turn ended as a pass or a reaction: what it put on screen goes, except a host's
     * thinking, which stays as a finished thinking card without the words (a 1:1 chat keeps its
     * thinking too).
     */
    fun withdraw(conversation: Conversation): Conversation {
        val onScreen = shownIds()
        if (onScreen.isEmpty()) return conversation
        val kept = if (!showsThinking) {
            emptyList()
        } else {
            latest.filter { it.id in onScreen }.mapNotNull { RoomVisibility.thinkingOnly(it)?.finishReasoning() }
        }
        return conversation.removeRoomMessages(onScreen - kept.mapTo(HashSet()) { it.id }).upsertRoomMessages(kept)
    }

    /**
     * The turn failed: what it wrote that is not on screen yet shows now, its last message marked
     * failed, as in a 1:1 chat. False when it wrote nothing to show. [edit] as in [reveal].
     */
    fun revealFailed(edit: (UIMessage) -> UIMessage = { it }): Boolean {
        val last = latest.lastOrNull { !it.parts.isEmptyUIMessage() } ?: return false
        reveal(edit = edit, then = { it.stampFailedById(last.id) })
        return true
    }

    fun ownLast(conversation: Conversation): UIMessage? =
        conversation.currentMessages.lastOrNull { it.id in opened }

    /** The finished turn's text (assistant text parts only). */
    fun finalText(): String = latest.joinToString("\n") { message ->
        message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
    }.trim()

    /** It ran a tool other than [ROOM_PASS_TOOL] (staying quiet is not work). */
    fun usedTools(): Boolean = latest.any { message -> message.parts.any { it is UIMessagePart.Tool && !RoomPass.isPassTool(it) } }

    /** Its [ROOM_PASS_TOOL] call ([RoomPass.call]): it stays quiet, or reacts. Null when it made none. */
    fun passCall(): RoomPass.Call? = RoomPass.call(latest)

    fun parkedToolIds(): List<String> = latest.flatMap { message ->
        message.parts.filterIsInstance<UIMessagePart.Tool>().filter { it.isPending }.map { it.toolCallId }
    }
}

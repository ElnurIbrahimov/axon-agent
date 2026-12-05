package me.rerere.rikkahub.ui.components.room

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.room.MemberPresence
import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.room.RoomPass
import me.rerere.rikkahub.room.RoomPresence
import me.rerere.rikkahub.room.RoomReplyLength
import me.rerere.rikkahub.room.RoomStanding
import me.rerere.rikkahub.room.RoomVoice
import me.rerere.rikkahub.room.RoomWavePlanner
import me.rerere.rikkahub.room.RoundPhase
import me.rerere.rikkahub.room.WaveInput
import me.rerere.rikkahub.ui.theme.AgentInk
import kotlin.uuid.Uuid

// ---- who is speaking: the face's colours, the ring ----

/** An agent's monogram colours: a soft fill of its ink, and the initial in the ink itself. */
@Composable
@ReadOnlyComposable
fun agentMonogramColors(ink: AgentInk): Pair<Color, Color> {
    val surface = MaterialTheme.colorScheme.surface
    val alpha = if (surface.luminance() < 0.5f) 0.24f else 0.16f
    return ink.ink.copy(alpha = alpha).compositeOver(surface) to ink.ink
}

/** What the ring around a member's face shows for where its turn stands. */
fun ringPresenceOf(member: MemberPresence?, picking: Boolean = false, ready: Boolean = false): RingPresence {
    if (member == null) return if (picking) RingPresence.QUEUED else RingPresence.IDLE
    // Its turn is over and its reply is shown next ([RoomPresence.readyNext]): a lit rim.
    if (ready && member.live) return RingPresence.READY
    return when (member.state) {
        MemberState.NEEDS_YOU -> RingPresence.NEEDS_YOU
        MemberState.FAILED -> RingPresence.FAILED
        MemberState.PASSED -> if (member.gist != null) RingPresence.RAISED_HAND else RingPresence.PASSED
        MemberState.QUEUED -> RingPresence.QUEUED
        MemberState.THINKING -> RingPresence.THINKING
        MemberState.TOOL, MemberState.WRITING -> RingPresence.WORKING
        MemberState.DONE, MemberState.REACTED -> RingPresence.DONE
        MemberState.STOPPED -> RingPresence.IDLE
    }
}

// ---- what a member is doing ----

/** What a working member is doing, in words he would use. */
enum class RoomPhaseKind { THINKING, WRITING, SEARCHING, READING, MEMORY, CALENDAR, PHONE, BROWSER, BOARD, HANDING_OFF, TOOL }

private val READ_TOOLS = setOf("web_fetch", "web_extract", "scrape_web")
private val PHONE_TOOLS = setOf(
    "read_window_tree", "take_screenshot", "launch_app", "open_url", "tap", "long_press", "set_text", "type_text",
    "swipe", "scroll", "press_key", "go_back", "go_home",
)
private val BOARD_TOOLS = setOf("room_board", "room_task", "room_claims")

fun roomPhaseKind(state: MemberState, toolName: String?): RoomPhaseKind {
    if (state == MemberState.WRITING) return RoomPhaseKind.WRITING
    if (state != MemberState.TOOL) return RoomPhaseKind.THINKING
    val name = toolName.orEmpty().substringAfterLast("__").lowercase()
    return when {
        name.isEmpty() -> RoomPhaseKind.TOOL
        name == "search_web" || name.contains("web_search") -> RoomPhaseKind.SEARCHING
        name in READ_TOOLS -> RoomPhaseKind.READING
        name.startsWith("browser") -> RoomPhaseKind.BROWSER
        name in BOARD_TOOLS -> RoomPhaseKind.BOARD
        name.contains("delegate") || name.contains("sub_agent") || name.startsWith("spawn") -> RoomPhaseKind.HANDING_OFF
        name.contains("memory") -> RoomPhaseKind.MEMORY
        name.contains("calendar") -> RoomPhaseKind.CALENDAR
        name in PHONE_TOOLS -> RoomPhaseKind.PHONE
        else -> RoomPhaseKind.TOOL
    }
}

/** Whole seconds since [sinceMs], or null when the start is unknown. */
fun roomElapsedSeconds(sinceMs: Long, nowMs: Long): Long? =
    if (sinceMs <= 0L) null else ((nowMs - sinceMs) / 1000L).coerceAtLeast(0L)

/** The first [max] names, and how many more there are ("Rex, Juno +2"). */
fun roomNamesShown(names: List<String>, max: Int = 2): Pair<List<String>, Int> =
    names.take(max) to (names.size - max).coerceAtLeast(0)

/** The round is choosing who answers and nobody has started. */
val RoomPresence.picking: Boolean get() = phase == RoundPhase.PICKING

/** The list's live tray has something to show: a pick under way, a member with nothing on screen yet, or replies to come. */
fun RoomPresence.showsLiveTray(): Boolean =
    picking || members.values.any { it.live && it.messageIds.isEmpty() } || (active && upNext.isNotEmpty())

// ---- who the draft goes to ----

/** Who will really answer the draft, from the room's own plan (B6: the line used to say "everyone"). */
sealed interface RoomAudience {
    /** Only an acknowledgement: nobody needs to answer. */
    data object NoReply : RoomAudience

    /** These members, and only they (named, replied to, or the one voice left). */
    data class Named(val members: List<Uuid>) : RoomAudience

    /** Everyone answers on their own, without reading each other (@everyone, "Decide:", lead first off). */
    data class Everyone(val members: List<Uuid>) : RoomAudience

    /**
     * [lead] answers first; then the others named ([then]) answer having read it; [maybe]: the
     * rest, who add something only if they have it.
     */
    data class LeadFirst(val lead: Uuid, val then: List<Uuid>, val maybe: List<Uuid>) : RoomAudience

    /** Everyone at once, but only those of [pool] with something to add. */
    data class Picked(val pool: List<Uuid>) : RoomAudience
}

/**
 * The audience of [draft] from the same plan the round will run ([RoomWavePlanner.audience]):
 * @names, replies, @everyone and "Decide:" as written; otherwise the voiced members, lead first or
 * all at once as the room is set, narrowed by the pick when it will run. A blank draft reads as an
 * ordinary message to the room.
 */
fun roomAudience(
    draft: String,
    members: List<Uuid>,
    hostId: Uuid,
    names: Map<Uuid, String>,
    voiceOf: (Uuid) -> RoomVoice,
    leadFirst: Boolean,
    smartPick: Boolean,
    /** A chat room: a hello is answered by everyone, and a small one has no pick ([RoomConfig.SOCIAL_OPEN_MAX]). */
    social: Boolean = false,
    /** The member he was just talking to ([me.rerere.rikkahub.room.RoomFollowUp.target]). */
    followUp: Uuid? = null,
    /** The last member message with words ([me.rerere.rikkahub.room.RoomFollowUp.lastAgent]). */
    lastAgent: Pair<Uuid, String>? = null,
    /** Today's budget is used up: the host answers alone. */
    capReached: Boolean = false,
): RoomAudience {
    val planned = RoomWavePlanner.audience(
        WaveInput(
            text = draft, members = members, hostId = hostId, names = names, ownerName = "", voiceOf = voiceOf,
            leadFirst = leadFirst, social = social, followUp = followUp, lastAgent = lastAgent, capReached = capReached,
        ),
        smartPick = smartPick && !(social && members.size <= me.rerere.rikkahub.room.RoomConfig.SOCIAL_OPEN_MAX),
    )
    val answer = planned.answer
    if (answer.isEmpty()) return RoomAudience.NoReply
    val lead = planned.lead
    if (lead != null) {
        val then = answer.filter { it != lead && it !in planned.mayChimeIn }
        return RoomAudience.LeadFirst(lead, then, maybe = planned.mayChimeIn.filter { it != lead })
    }
    if (planned.blind && answer.size > 1) {
        return if (planned.pickMayNarrow) RoomAudience.Picked(answer) else RoomAudience.Everyone(answer)
    }
    return RoomAudience.Named(answer)
}

// ---- where the room stands ----

/** One part of the room's standing: "Agreed: Gabala". */
data class StandingLine(val kind: Kind, val text: String) {
    enum class Kind { AGREED, DISPUTED, WAITING }
}

/**
 * The list index after which the standing line goes: the last message of the round that [anchorId]
 * (the owner's message) started, when at least two members spoke in it. -1 otherwise. An aside's
 * line in the round neither ends it nor holds the standing.
 */
fun roomStandingIndex(messages: List<UIMessage>, anchorId: String?): Int {
    if (anchorId.isNullOrBlank()) return -1
    val start = messages.indexOfFirst { it.id.toString() == anchorId }
    if (start < 0) return -1
    var end = start
    var next = start + 1
    while (next < messages.size && !me.rerere.rikkahub.room.RoomAside.opensRound(messages[next])) {
        if (!me.rerere.rikkahub.room.RoomAside.isLine(messages[next])) end = next
        next++
    }
    if (end == start) return -1
    val speakers = (start + 1..end)
        .map { messages[it] }
        .filter { it.role == MessageRole.ASSISTANT && !RoomPass.isDropped(it) }
        .map { it.speakerId }
        .distinct()
    return if (speakers.size >= 2) end else -1
}

/** The standing's three parts, the empty ones left out (and a "Disputed: none"). */
fun roomStandingLines(agreed: String, disputed: String, open: String): List<StandingLine> = listOfNotNull(
    agreed.trim().takeIf { it.isNotEmpty() }?.let { StandingLine(StandingLine.Kind.AGREED, it) },
    disputed.trim().takeIf { RoomStanding(disputed = it).disagrees }?.let { StandingLine(StandingLine.Kind.DISPUTED, it) },
    open.trim().takeIf { it.isNotEmpty() }?.let { StandingLine(StandingLine.Kind.WAITING, it) },
)

/**
 * The "Agreed · Disputed" card under a round shows only when they really disagree, or once he
 * asked for a sum-up ([summedUp]). Agreement alone stays out of the way: the closing line says it.
 */
fun roomStandingShows(standing: RoomStanding?, summedUp: Boolean): Boolean =
    standing != null && !standing.isEmpty && (standing.disagrees || summedUp)

// ---- brevity ----

/**
 * A room reply that folds when long: side talk and team steps ([RoomReplyLength.folds]). The
 * turn's role decides it before the reply shows, so a folding reply is folded while it is written
 * too and never snaps shut when it ends; the host, a member he named and a reply to him never fold.
 * Never the owner's messages, a pass marker, or a reply waiting on his OK.
 */
fun roomReplyFolds(message: UIMessage): Boolean {
    if (message.role != MessageRole.ASSISTANT) return false
    if (RoomPass.isDropped(message)) return false
    if (message.parts.any { it is UIMessagePart.Tool && it.isPending }) return false
    val reason = message.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().firstOrNull()?.reason
    return RoomReplyLength.ofWire(reason).folds
}

// ---- the top bar ----

/**
 * How the room's top bar fits a title slot of a given width: how many faces it shows (the rest as
 * "+N"), how big, and whether the live line keeps its ticking seconds. A phone's slot is only
 * about 210 to 250dp, so it gets fewer, smaller faces, and the line spends its room on
 * "Penny · Searching the web" rather than on "· 12s".
 */
data class RoomTopBarFit(val faces: Int, val faceSize: Dp, val seconds: Boolean)

fun roomTopBarFit(members: Int, width: Dp): RoomTopBarFit {
    val (most, size) = when {
        width >= 320.dp -> 4 to 28.dp
        width >= 280.dp -> 3 to 28.dp
        width >= 240.dp -> 3 to 24.dp
        else -> 2 to 24.dp
    }
    val faces = minOf(members, most).coerceAtLeast(0)
    val more = if (members > faces) TOP_BAR_MORE else 0.dp
    val taken = size * faces + TOP_BAR_FACE_GAP * (faces - 1).coerceAtLeast(0) + more + TOP_BAR_GAP
    return RoomTopBarFit(faces = faces, faceSize = size, seconds = width - taken >= TOP_BAR_LINE_FOR_SECONDS)
}

/** Between two faces in the top bar, and between the faces and the name. */
val TOP_BAR_FACE_GAP = 2.dp
val TOP_BAR_GAP = 10.dp
private val TOP_BAR_MORE = 20.dp
private val TOP_BAR_LINE_FOR_SECONDS = 200.dp

// ---- names ----

/** The room's own name: its title, else what it is for, else who is in it. Never "New chat". */
fun roomTitle(title: String, purpose: String, names: List<String>, separator: String): String =
    title.trim().ifEmpty { purpose.trim().ifEmpty { names.joinToString(separator) } }

/**
 * The line under the room's name when nothing is happening: what the room is for, when the title
 * says something else; otherwise who is in it.
 */
fun roomIdleLine(title: String, purpose: String, names: List<String>, separator: String): String {
    val what = purpose.trim()
    val called = title.trim()
    return if (called.isNotEmpty() && what.isNotEmpty() && what != called) what else names.joinToString(separator)
}

/** Names used by more than one agent (trimmed, any case), as first written. */
fun duplicateAgentNames(names: List<String>): Set<String> =
    names.map { it.trim() }
        .filter { it.isNotEmpty() }
        .groupBy { it.lowercase() }
        .filterValues { it.size > 1 }
        .map { it.value.first() }
        .toSet()

/** [wanted], or "[wanted] 2", "3"... when an existing agent already has the name. */
fun uniqueAgentName(wanted: String, taken: Collection<String>): String {
    val base = wanted.trim()
    val used = taken.map { it.trim().lowercase() }.toSet()
    if (base.lowercase() !in used) return base
    var n = 2
    while ("$base $n".lowercase() in used) n++
    return "$base $n"
}

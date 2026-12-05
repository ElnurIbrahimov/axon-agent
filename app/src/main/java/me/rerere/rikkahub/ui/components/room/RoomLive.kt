package me.rerere.rikkahub.ui.components.room

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import me.rerere.ai.ui.Reaction
import me.rerere.ai.ui.UIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.GitFork
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.rikkahub.R
import me.rerere.rikkahub.room.MemberPresence
import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.room.RoomAgreement
import me.rerere.rikkahub.room.RoomAgreementKind
import me.rerere.rikkahub.room.RoomConfig
import me.rerere.rikkahub.room.RoomIndependence
import me.rerere.rikkahub.room.RoomPresence
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.hooks.LocalMotionHeld
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.theme.SourceSerif
import me.rerere.rikkahub.ui.theme.appSurfaces
import kotlin.uuid.Uuid

/** What the room is doing right now; provided around the chat in a room. */
val LocalRoomPresence = staticCompositionLocalOf { RoomPresence.EMPTY }

/** Finds a message by id (a folded near-copy is read from here). */
val LocalRoomMessageLookup = staticCompositionLocalOf<(Uuid) -> UIMessage?> { { null } }

/** How each "agrees" came about, keyed by [me.rerere.rikkahub.room.RoomIndependence.key]. */
val LocalRoomAgreements = staticCompositionLocalOf<Map<String, RoomAgreement>> { emptyMap() }

/** "Thinking", "Writing", "Searching the web", "Using Termux command". */
@Composable
fun roomPhaseText(state: MemberState, toolName: String?): String = when (roomPhaseKind(state, toolName)) {
    RoomPhaseKind.THINKING -> stringResource(R.string.room_phase_thinking)
    RoomPhaseKind.WRITING -> stringResource(R.string.room_phase_writing)
    RoomPhaseKind.SEARCHING -> stringResource(R.string.room_phase_searching)
    RoomPhaseKind.READING -> stringResource(R.string.room_phase_reading)
    RoomPhaseKind.MEMORY -> stringResource(R.string.room_phase_memory)
    RoomPhaseKind.CALENDAR -> stringResource(R.string.room_phase_calendar)
    RoomPhaseKind.PHONE -> stringResource(R.string.room_phase_phone)
    RoomPhaseKind.BROWSER -> stringResource(R.string.room_phase_browser)
    RoomPhaseKind.BOARD -> stringResource(R.string.room_phase_board)
    RoomPhaseKind.HANDING_OFF -> stringResource(R.string.room_phase_handoff)
    RoomPhaseKind.TOOL -> stringResource(
        R.string.room_phase_tool,
        toolName?.let { me.rerere.rikkahub.ui.components.message.tools.humanToolName(it) }.orEmpty(),
    )
}

/** The wall clock, once a second while [running]; still otherwise. */
@Composable
private fun rememberNowMs(running: Boolean): Long {
    val now by produceState(System.currentTimeMillis(), running) {
        value = System.currentTimeMillis()
        while (running) {
            delay(1_000)
            value = System.currentTimeMillis()
        }
    }
    return now
}

/** "7s", "1m 05s"; null when the start is unknown. */
@Composable
internal fun elapsedText(seconds: Long?): String? {
    if (seconds == null) return null
    return if (seconds < 60) {
        stringResource(R.string.room_live_seconds, seconds.toString())
    } else {
        stringResource(R.string.room_live_minutes, (seconds / 60).toString(), (seconds % 60).toString().padStart(2, '0'))
    }
}

/** [text] with each member's name in its colour (whole words only). */
fun inkMemberNames(text: String, roster: RoomRoster): AnnotatedString = buildAnnotatedString {
    append(text)
    roster.members.forEach { peer ->
        val name = peer.name
        if (name.isBlank()) return@forEach
        var from = 0
        while (from < text.length) {
            val at = text.indexOf(name, from)
            if (at < 0) break
            val end = at + name.length
            val before = text.getOrNull(at - 1)
            val after = text.getOrNull(end)
            if ((before == null || !before.isLetterOrDigit()) && (after == null || !after.isLetterOrDigit())) {
                addStyle(SpanStyle(color = peer.ink.ink, fontWeight = FontWeight.SemiBold), at, end)
            }
            from = end
        }
    }
}

/**
 * The room's top bar: its members' faces, each ring showing where its turn stands (turning slowly
 * at rest), the room's own name in the serif, and one live line under it saying what is happening
 * (at rest, who is in the room). Tap the name for the chat's options; tap the faces or the line
 * for the room. Tap a raised hand (or a member the pick left out) to let it speak; long-press a
 * working one to send it a note. While not [visible] (the drawer over it, the app not in front)
 * everything in it holds still: no frame loop for faces nobody sees. It fits its slot
 * ([roomTopBarFit]): on a phone fewer, smaller faces, and the line keeps who and what over the
 * seconds. An incognito or forked chat shows the same small marks before the name as a 1:1 one.
 */
@Composable
fun RoomTopBarTitle(
    chatTitle: String,
    purpose: String,
    roster: RoomRoster,
    presence: RoomPresence,
    onOpenRoom: () -> Unit,
    onOpenOptions: () -> Unit,
    onLetSpeak: (Uuid) -> Unit,
    visible: Boolean,
    modifier: Modifier = Modifier,
    /** Long-press a working member's face: send it a note. */
    onNudge: (Uuid) -> Unit = {},
    /** An incognito chat: the eye-off mark before the name. */
    isEphemeral: Boolean = false,
    /** A fork: the fork mark before the name. */
    isFork: Boolean = false,
    /** N4, a chat room: whoever is writing shows as typing, with no seconds, and nobody "stayed quiet". */
    social: Boolean = false,
) {
    CompositionLocalProvider(LocalMotionHeld provides !visible) {
        val separator = stringResource(R.string.room_list_separator)
        val names = roster.members.map { it.name }
        BoxWithConstraints(modifier = modifier) {
            val fit = roomTopBarFit(roster.members.size, maxWidth)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(TOP_BAR_GAP),
            ) {
                TopBarFaces(
                    roster = roster,
                    presence = presence,
                    fit = fit,
                    visible = visible,
                    description = names.joinToString(separator),
                    onOpenRoom = onOpenRoom,
                    onLetSpeak = onLetSpeak,
                    onNudge = onNudge,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (isEphemeral) {
                            Icon(
                                imageVector = HugeIcons.ViewOff,
                                contentDescription = stringResource(R.string.incognito_label),
                                modifier = Modifier.size(12.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.width(4.dp))
                        }
                        if (isFork) {
                            Icon(
                                imageVector = HugeIcons.GitFork,
                                contentDescription = stringResource(R.string.chat_forked_badge),
                                modifier = Modifier.size(12.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(4.dp))
                        }
                        Text(
                            text = roomTitle(chatTitle, purpose, names, separator),
                            style = MaterialTheme.typography.titleMedium.copy(fontFamily = SourceSerif),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .clip(MaterialTheme.shapes.small)
                                .clickable(onClick = onOpenOptions),
                        )
                    }
                    TopBarLiveLine(
                        roster = roster,
                        presence = presence,
                        idle = roomIdleLine(chatTitle, purpose, names, separator),
                        seconds = fit.seconds && !social,
                        ticking = visible,
                        onOpenRoom = onOpenRoom,
                        onLetSpeak = onLetSpeak,
                        social = social,
                    )
                }
            }
        }
    }
}

/** [RoomTopBarFit.faces] members' faces side by side, then "+2"; a tap opens the room. */
@Composable
private fun TopBarFaces(
    roster: RoomRoster,
    presence: RoomPresence,
    fit: RoomTopBarFit,
    visible: Boolean,
    description: String,
    onOpenRoom: () -> Unit,
    onLetSpeak: (Uuid) -> Unit,
    onNudge: (Uuid) -> Unit,
) {
    val shown = roster.members.take(fit.faces)
    val more = roster.members.size - shown.size
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TOP_BAR_FACE_GAP),
        modifier = Modifier
            .clip(CircleShape)
            .clickable(onClick = onOpenRoom)
            .semantics { contentDescription = description },
    ) {
        shown.forEach { peer ->
            val member = presence.members[peer.id]
            val letSpeak = member?.state == MemberState.PASSED && (member.gist != null || member.skipped)
            val working = member?.live == true || member?.state == MemberState.QUEUED
            val letSpeakLabel = stringResource(R.string.room_let_speak, peer.name)
            AgentFace(
                peer = peer,
                presence = ringPresenceOf(member, presence.picking, ready = peer.id == presence.readyNext),
                size = fit.faceSize,
                visible = visible,
                modifier = when {
                    letSpeak -> Modifier.clickable(onClickLabel = letSpeakLabel) { onLetSpeak(peer.id) }
                    working -> Modifier.combinedClickable(onClick = onOpenRoom, onLongClick = { onNudge(peer.id) })
                    else -> Modifier
                },
            )
        }
        if (more > 0) {
            Text(
                text = "+$more",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 2.dp, end = 4.dp),
            )
        }
    }
}

/**
 * What the room is doing, in one line; [idle] when nothing is. With [seconds] it says how long,
 * ticking while [ticking]; without, who and what keep the room.
 */
@Composable
private fun TopBarLiveLine(
    roster: RoomRoster,
    presence: RoomPresence,
    idle: String,
    seconds: Boolean,
    ticking: Boolean,
    onOpenRoom: () -> Unit,
    onLetSpeak: (Uuid) -> Unit,
    social: Boolean = false,
) {
    val reduced = rememberReducedMotion()
    val now = rememberNowMs(presence.active && ticking && seconds)
    val line = roomLiveLine(roster, presence, idle, now, seconds, social)
    var handsOpen by remember { mutableStateOf(false) }
    Box {
        AnimatedContent(
            targetState = line,
            transitionSpec = {
                if (reduced) EnterTransition.None togetherWith ExitTransition.None else fadeIn() togetherWith fadeOut()
            },
            contentKey = { it.kind },
            label = "roomLiveLine",
        ) { shown ->
            Text(
                text = shown.text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    // The seconds tick every second; TalkBack hears the line without them.
                    .semantics {
                        liveRegion = LiveRegionMode.Polite
                        contentDescription = shown.spoken
                    }
                    .clip(MaterialTheme.shapes.small)
                    .clickable {
                        when {
                            shown.handOf != null -> onLetSpeak(shown.handOf)
                            shown.hands.size > 1 -> handsOpen = true
                            else -> onOpenRoom()
                        }
                    },
            )
        }
        me.rerere.rikkahub.ui.components.ui.AppDropdownMenu(expanded = handsOpen && line.hands.size > 1, onDismissRequest = { handsOpen = false }) {
            line.hands.mapNotNull { roster.peer(it) }.forEach { peer ->
                val gist = presence.raisedHands[peer.id].orEmpty()
                me.rerere.rikkahub.ui.components.ui.AppMenuItem(
                    text = {
                        Column {
                            Text(peer.name, color = peer.ink.ink, fontWeight = FontWeight.SemiBold)
                            if (gist.isNotBlank()) {
                                Text(
                                    text = gist,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    },
                    leadingIcon = {
                        AgentFace(peer = peer, size = 20.dp, presence = RingPresence.RAISED_HAND)
                    },
                    onClick = {
                        handsOpen = false
                        onLetSpeak(peer.id)
                    },
                )
            }
        }
    }
}

/**
 * One line for the top bar, by priority: needs you, the hop limit, the pick, who is working (with
 * what and for how long), who is up next, raised hands, the budget, who the pick left quiet.
 * [spoken] is [text] without the ticking seconds (left out entirely when not [withSeconds]). [handOf]: a tap lets this member speak;
 * [hands]: several raised hands, a tap lists them.
 */
data class RoomLiveLineText(
    val kind: String,
    val text: AnnotatedString,
    val handOf: Uuid? = null,
    val spoken: String = text.text,
    val hands: List<Uuid> = emptyList(),
)

@Composable
private fun roomLiveLine(
    roster: RoomRoster,
    presence: RoomPresence,
    purpose: String,
    nowMs: Long,
    withSeconds: Boolean = true,
    /** A chat room: "Leonie is typing…", and no "stayed quiet" after a round. */
    social: Boolean = false,
): RoomLiveLineText {
    fun named(peer: RoomPeer?, rest: String) = buildAnnotatedString {
        if (peer != null) withStyle(SpanStyle(color = peer.ink.ink, fontWeight = FontWeight.SemiBold)) { append(peer.name) }
        append(rest)
    }
    val separator = stringResource(R.string.room_list_separator)
    fun names(peers: List<RoomPeer>): String {
        val (shown, more) = roomNamesShown(peers.map { it.name })
        return shown.joinToString(separator) + if (more > 0) " +$more" else ""
    }
    val members = presence.members
    roster.members.firstOrNull { members[it.id]?.state == MemberState.NEEDS_YOU }?.let { peer ->
        return RoomLiveLineText("needs", AnnotatedString(stringResource(R.string.room_live_needs_you, peer.name)))
    }
    if (presence.continueOffer) {
        return RoomLiveLineText("hops", AnnotatedString(stringResource(R.string.room_live_hop_cap)))
    }
    val live = roster.members.filter { members[it.id]?.live == true }
    if (live.isEmpty() && presence.picking) {
        return RoomLiveLineText("picking", AnnotatedString(stringResource(R.string.room_live_picking)))
    }
    // A chat room: who is writing, as typing (a tool still says what it does).
    val typing = live.filter { members.getValue(it.id).state != MemberState.TOOL }
    if (social && live.isNotEmpty() && typing.size == live.size) {
        val said = if (typing.size == 1) {
            stringResource(R.string.room_live_typing, typing.first().name)
        } else {
            stringResource(R.string.room_live_typing_many, names(typing))
        }
        return RoomLiveLineText("typing:${typing.map { it.id }}", inkMemberNames(said, roster))
    }
    if (live.size == 1) {
        val peer = live.first()
        val p = members.getValue(peer.id)
        val phase = " · " + roomPhaseText(p.state, p.toolName)
        val seconds = elapsedText(roomElapsedSeconds(p.sinceMs, nowMs).takeIf { withSeconds })
        return RoomLiveLineText(
            kind = "one:${peer.id}:${p.state}",
            text = named(peer, phase + seconds?.let { " · $it" }.orEmpty()),
            spoken = peer.name + phase,
        )
    }
    if (live.size > 1) {
        val said = stringResource(R.string.room_live_names_answering, names(live))
        val seconds = elapsedText(roomElapsedSeconds(presence.startedAtMs, nowMs).takeIf { withSeconds })
        return RoomLiveLineText("many", inkMemberNames(said + seconds?.let { " · $it" }.orEmpty(), roster), spoken = said)
    }
    val next = presence.upNext.mapNotNull { id -> roster.members.firstOrNull { it.id == id } }
    if (presence.active && next.isNotEmpty()) {
        return RoomLiveLineText("next", inkMemberNames(stringResource(R.string.room_live_up_next, names(next)), roster))
    }
    val hands = roster.members.filter { it.id in presence.raisedHands }
    if (hands.size == 1) {
        val peer = hands.first()
        return RoomLiveLineText(
            "hand:${peer.id}",
            inkMemberNames(stringResource(R.string.room_live_raised_hand, peer.name), roster),
            handOf = peer.id,
        )
    }
    if (hands.size > 1) {
        return RoomLiveLineText(
            "hands",
            inkMemberNames(stringResource(R.string.room_live_hands, names(hands)), roster),
            hands = hands.map { it.id },
        )
    }
    if (presence.budgetStop) {
        return RoomLiveLineText("budget", AnnotatedString(stringResource(R.string.room_live_budget)))
    }
    // After a round: no counts and no cost here (the closing line says how it ended). Members the
    // pick left out stay on offer: one tap lets the first of them speak (or tap its face).
    val satOut = presence.skippedMembers.mapNotNull { roster.peer(it) }
    if (!social && presence.phase == me.rerere.rikkahub.room.RoundPhase.ENDED && satOut.isNotEmpty()) {
        return RoomLiveLineText(
            "done-skipped",
            inkMemberNames(stringResource(R.string.room_live_done_skipped, names(satOut)), roster),
            handOf = satOut.first().id,
        )
    }
    val idle = purpose.ifBlank { roster.members.joinToString(separator) { it.name } }
    return RoomLiveLineText("idle", AnnotatedString(idle))
}

/**
 * The list's live rows, where the next replies will appear: "Picking who answers…" while the
 * room chooses, each member working with nothing on screen yet ("Juno · Searching the web · 7s",
 * its face in the gutter and its name where its message's name will be, so it turns into its
 * message in place), and the members up next.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RoomLiveTray(
    roster: RoomRoster,
    presence: RoomPresence,
    modifier: Modifier = Modifier,
    /** N4, a chat room: a member writing with nothing on screen yet reads "typing…", without seconds. */
    social: Boolean = false,
) {
    val now = rememberNowMs(presence.active && !social)
    val pending = roster.members.filter { peer -> presence.members[peer.id]?.let { it.live && it.messageIds.isEmpty() } == true }
    val upNext = presence.upNext.mapNotNull { id -> roster.members.firstOrNull { it.id == id } }.filter { it !in pending }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (presence.picking && pending.isEmpty()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy((-6).dp)) {
                    roster.members.take(PICK_FACES).forEach { peer ->
                        AgentFace(peer = peer, presence = RingPresence.THINKING, size = 24.dp)
                    }
                }
                Text(
                    text = stringResource(R.string.room_live_picking),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        pending.forEach { peer -> PendingRow(peer, presence.members.getValue(peer.id), now, ready = peer.id == presence.readyNext, social = social) }
        if (upNext.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = ROOM_GUTTER),
            ) {
                Text(
                    text = stringResource(R.string.room_up_next),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(end = 2.dp),
                )
                upNext.forEach { peer ->
                    Surface(shape = CircleShape, color = peer.ink.wash) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(start = 3.dp, end = 10.dp, top = 3.dp, bottom = 3.dp),
                        ) {
                            AgentFace(peer = peer, size = 18.dp, ringed = false)
                            Text(
                                text = peer.name,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = peer.ink.ink,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PendingRow(peer: RoomPeer, member: MemberPresence, nowMs: Long, ready: Boolean, social: Boolean = false) {
    val seconds = elapsedText(roomElapsedSeconds(member.sinceMs, nowMs).takeIf { !social })
    val phase = if (social && member.state != MemberState.TOOL) stringResource(R.string.room_typing) else roomPhaseText(member.state, member.toolName)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(modifier = Modifier.width(ROOM_GUTTER)) {
            AgentFace(peer = peer, presence = ringPresenceOf(member, ready = ready), size = ROOM_FACE)
        }
        Text(
            text = peer.name,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = peer.ink.ink,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = phase + seconds?.let { " · $it" }.orEmpty(),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Faces shown while the room picks who answers. */
private const val PICK_FACES = 4

/**
 * Reactions under a room message ([messageId]): "Rex agrees" for a folded near-copy (tap to read
 * it), with how the agreement came about ("Rex agrees · independently"), and emoji chips from
 * agents or the owner.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RoomReactionRow(reactions: List<Reaction>, modifier: Modifier = Modifier, messageId: Uuid? = null) {
    val roster = LocalRoomRoster.current ?: return
    if (reactions.isEmpty()) return
    val lookup = LocalRoomMessageLookup.current
    val agreements = LocalRoomAgreements.current
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    Column(modifier = modifier.padding(top = 6.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            reactions.filter { it.kind == "dup" || it.kind == "agree" }.forEach { reaction ->
                val peer = reaction.from.toUuidOrNull()?.let { roster.peer(it) } ?: return@forEach
                val agreement = messageId?.let { agreements[RoomIndependence.key(it, reaction.from)] }
                val readFirst = agreement?.with?.let(roster::peer)?.name
                val how = when (agreement?.kind) {
                    RoomAgreementKind.SAME_SOURCE -> stringResource(R.string.room_agree_same_source)
                    RoomAgreementKind.AFTER_READING -> readFirst?.let { stringResource(R.string.room_agree_after_reading, it) }
                    RoomAgreementKind.INDEPENDENTLY -> stringResource(R.string.room_agree_independently)
                    null -> null
                }
                ReactionChip(
                    onClick = { if (reaction.messageId != null) open = if (open == reaction.messageId) null else reaction.messageId },
                ) {
                    Text(
                        text = buildAnnotatedString {
                            withStyle(SpanStyle(color = peer.ink.ink, fontWeight = FontWeight.SemiBold)) { append(peer.name) }
                            append(" ")
                            append(stringResource(R.string.room_agrees_suffix))
                            if (how != null) append(" · $how")
                        },
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            reactions.filter { it.kind != "dup" && it.kind != "agree" }.groupBy { it.emoji }.forEach { (emoji, group) ->
                ReactionChip(onClick = null) {
                    Text(text = emoji, style = MaterialTheme.typography.labelLarge)
                    group.mapNotNull { it.from.toUuidOrNull()?.let { id -> roster.peer(id) } }.take(3).forEach { peer ->
                        AgentFace(peer = peer, size = 14.dp, ringed = false)
                    }
                }
            }
        }
        val openId = open?.toUuidOrNull()
        AnimatedVisibility(visible = openId != null) {
            val message = openId?.let(lookup)
            if (message != null) {
                val peer = roster.peer(message.speakerId)
                Column(modifier = Modifier.padding(top = 8.dp, start = 4.dp)) {
                    Text(
                        text = stringResource(R.string.room_said_same, peer?.name.orEmpty()),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    MarkdownBlock(content = message.toText())
                }
            }
        }
    }
}

/** A small outlined chip under a room message (a reaction, or a closing line's next step). */
@Composable
internal fun ReactionChip(onClick: (() -> Unit)?, content: @Composable () -> Unit) {
    val surfaces = MaterialTheme.appSurfaces
    val shape = CircleShape
    val body: @Composable () -> Unit = {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        ) { content() }
    }
    if (onClick != null) {
        Surface(onClick = onClick, shape = shape, color = surfaces.raised, border = BorderStroke(1.dp, surfaces.hairline), content = body)
    } else {
        Surface(shape = shape, color = surfaces.raised, border = BorderStroke(1.dp, surfaces.hairline), content = body)
    }
}

/** At the hand-off limit: let the agents continue, or stop here. */
@Composable
fun RoomHopCapRow(onContinue: () -> Unit, onStop: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = stringResource(R.string.room_hop_cap_title),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppQuietButton(onClick = onContinue, accent = true) { Text(stringResource(R.string.room_hop_continue)) }
            AppQuietButton(onClick = onStop) { Text(stringResource(R.string.room_hop_stop)) }
        }
    }
}

/** Today's room budget is used up: the host answers alone until the owner lifts it. */
@Composable
fun RoomBudgetBar(capText: String, onRaise: () -> Unit, onOnce: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        modifier = modifier.padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            Text(
                text = stringResource(R.string.room_budget_used, capText),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                AppQuietButton(onClick = onRaise, contentColor = MaterialTheme.colorScheme.onTertiaryContainer) {
                    Text(stringResource(R.string.room_budget_raise))
                }
                AppQuietButton(onClick = onOnce, contentColor = MaterialTheme.colorScheme.onTertiaryContainer) {
                    Text(stringResource(R.string.room_budget_once))
                }
            }
        }
    }
}

/** Draft mentions in each agent's colour (null outside a room). */
@Composable
fun rememberRoomMentionStyle(): androidx.compose.foundation.text.input.OutputTransformation? {
    val roster = LocalRoomRoster.current ?: return null
    return remember(roster) {
        val ids = roster.members.map { it.id }
        val names = roster.members.associate { it.id to it.name }
        androidx.compose.foundation.text.input.OutputTransformation {
            val text = asCharSequence().toString()
            me.rerere.rikkahub.room.RoomMention.mentions(text, ids, names).forEach { mention ->
                val ink = mention.member?.let { roster.peer(it)?.ink?.ink }
                if (ink != null) addStyle(SpanStyle(color = ink, fontWeight = FontWeight.SemiBold), mention.start, mention.end)
            }
        }
    }
}

/**
 * Who the draft goes to, in plain words after their small faces, from the plan the round will
 * run: "Rex, Juno", "Axon, then Rex", "Axon, then maybe Rex", "Everyone answers", "Whoever has
 * something to add", "No reply needed". The faces of members who may stay quiet are faded. Tap to
 * choose a recipient (or whisper). The older one-at-a-time rooms say who is named, else "Everyone".
 */
@Composable
fun RoomToLine(
    roster: RoomRoster,
    draft: String,
    /** The room's settings: the line follows the room's own plan for the draft. */
    config: RoomConfig,
    modifier: Modifier = Modifier,
    /** The chat so far: who he was just talking to and what was last asked, as the round reads them. */
    messages: List<me.rerere.ai.ui.UIMessage> = emptyList(),
    /** He tapped "Everyone, just this once": the next round ignores today's budget. */
    allowedOnce: Boolean = false,
    onPick: (RoomPeer?) -> Unit = {},
    /** Whisper the next message to this member; null hides whispering. */
    onWhisper: ((RoomPeer) -> Unit)? = null,
) {
    var menu by remember { mutableStateOf(false) }
    val talk = remember(messages, roster) {
        val members = roster.members.map { it.id }
        val names = roster.members.associate { it.id to it.name }
        me.rerere.rikkahub.room.RoomFollowUp.target(messages, members, roster.hostId, names, ownerName = "") to
            me.rerere.rikkahub.room.RoomFollowUp.lastAgent(messages, roster.hostId)
    }
    val audience = remember(draft, roster, config, talk, allowedOnce) {
        val members = roster.members.map { it.id }
        val names = roster.members.associate { it.id to it.name }
        if (config.parallel) {
            roomAudience(
                draft, members, roster.hostId, names, config::voiceOf, config.leadFirst, config.smartPick,
                social = config.kindOf() == me.rerere.rikkahub.room.RoomKind.SOCIAL,
                followUp = talk.first,
                lastAgent = talk.second,
                capReached = config.overBudget(java.time.LocalDate.now().toString()) && !allowedOnce,
            )
        } else {
            oneAtATimeAudience(draft, members, names, config)
        }
    }
    val separator = stringResource(R.string.room_list_separator)
    fun names(ids: List<Uuid>): String {
        val (shown, more) = roomNamesShown(ids.mapNotNull { roster.peer(it)?.name })
        return shown.joinToString(separator) + if (more > 0) " +$more" else ""
    }
    // Who answers for sure, who may add; and the words.
    val (sure, maybe) = when (audience) {
        RoomAudience.NoReply -> emptyList<Uuid>() to emptyList()
        is RoomAudience.Named -> audience.members to emptyList()
        is RoomAudience.Everyone -> audience.members to emptyList()
        is RoomAudience.LeadFirst -> (listOf(audience.lead) + audience.then) to audience.maybe.takeIf { audience.then.isEmpty() }.orEmpty()
        is RoomAudience.Picked -> emptyList<Uuid>() to audience.pool
    }
    val words = when (audience) {
        RoomAudience.NoReply -> stringResource(R.string.room_to_no_reply)
        is RoomAudience.Named -> names(audience.members)
        is RoomAudience.Everyone -> stringResource(if (config.parallel) R.string.room_to_all_answer else R.string.room_to_everyone_item)
        is RoomAudience.LeadFirst -> {
            val lead = names(listOf(audience.lead))
            when {
                audience.then.isNotEmpty() -> stringResource(R.string.room_to_lead_then, lead, names(audience.then))
                audience.maybe.isNotEmpty() -> stringResource(R.string.room_to_lead_first, lead, names(audience.maybe))
                else -> lead
            }
        }
        is RoomAudience.Picked -> stringResource(R.string.room_to_picked)
    }
    val text = inkMemberNames(words, roster)
    val faces = (sure.map { it to true } + maybe.map { it to false }).take(TO_FACES)
    Box(modifier = modifier.padding(horizontal = 18.dp, vertical = 2.dp)) {
        Surface(onClick = { menu = true }, shape = RoundedCornerShape(8.dp), color = androidx.compose.ui.graphics.Color.Transparent) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            ) {
                if (faces.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.padding(end = 2.dp)) {
                        faces.forEach { (id, answers) ->
                            roster.peer(id)?.let { peer ->
                                AgentFace(
                                    peer = peer,
                                    size = TO_FACE,
                                    ringed = false,
                                    modifier = if (answers) Modifier else Modifier.alpha(MAYBE_ALPHA),
                                )
                            }
                        }
                    }
                }
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                androidx.compose.material3.Icon(
                    imageVector = me.rerere.hugeicons.HugeIcons.ArrowDown01,
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        me.rerere.rikkahub.ui.components.ui.AppDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            me.rerere.rikkahub.ui.components.ui.AppMenuItem(
                text = { Text(stringResource(R.string.room_to_everyone_item)) },
                onClick = {
                    menu = false
                    onPick(null)
                },
            )
            roster.members.forEach { peer ->
                me.rerere.rikkahub.ui.components.ui.AppMenuItem(
                    text = { Text(peer.name, color = peer.ink.ink, fontWeight = FontWeight.SemiBold) },
                    leadingIcon = {
                        AgentFace(peer = peer, size = 20.dp)
                    },
                    onClick = {
                        menu = false
                        onPick(peer)
                    },
                )
            }
            if (onWhisper != null) {
                androidx.compose.material3.HorizontalDivider()
                RoomWhisperChoices(roster) { peer ->
                    menu = false
                    onWhisper(peer)
                }
            }
        }
    }
}

/** The older one-at-a-time rooms: who is named, else everyone (@everyone, or every member who speaks unasked). */
private fun oneAtATimeAudience(draft: String, members: List<Uuid>, names: Map<Uuid, String>, config: RoomConfig): RoomAudience {
    val mentions = me.rerere.rikkahub.room.RoomMention.mentions(draft, members, names)
    // As the round hears it: "Leoni?" names her, "you guys" is everyone.
    val named = (mentions.mapNotNull { it.member } + me.rerere.rikkahub.room.RoomVocative.addressed(draft, members, names)).distinct()
    return when {
        mentions.any { it.everyone } || me.rerere.rikkahub.room.RoomVocative.toEveryone(draft) -> RoomAudience.Everyone(members)
        named.isEmpty() -> RoomAudience.Everyone(members.filter { config.voiceOf(it) != me.rerere.rikkahub.room.RoomVoice.NAMED_ONLY })
        else -> RoomAudience.Named(named)
    }
}

/** Faces before the To-line's words, at most this many, this big; a member who may stay quiet is faded. */
private const val TO_FACES = 4
private val TO_FACE = 16.dp
private const val MAYBE_ALPHA = 0.5f

private fun String.toUuidOrNull(): Uuid? = try {
    Uuid.parse(this)
} catch (notAnId: IllegalArgumentException) {
    null
}

/**
 * Room haptics while the chat is shown: a double tick when the room starts waiting on the owner
 * (an agent needs an OK, or the hand-offs hit the limit). The soft tick when a round settles
 * comes with its closing line (RoomRoundSummary.settleBeat). The system's touch feedback setting applies.
 */
@Composable
fun RoomHaptics(presence: RoomPresence) {
    val haptics = me.rerere.rikkahub.ui.components.ui.rememberAppHaptics()
    val asks = presence.needsYou || presence.continueOffer
    var hadAsk by remember { mutableStateOf(asks) }
    androidx.compose.runtime.LaunchedEffect(asks) {
        if (asks && !hadAsk) {
            haptics.tick()
            kotlinx.coroutines.delay(90)
            haptics.tick()
        }
        hadAsk = asks
    }
}

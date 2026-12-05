package me.rerere.rikkahub.ui.components.subagent

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.subagent.MemberLive
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.subagent.TeammateLook
import me.rerere.rikkahub.subagent.teammateFaceSource
import me.rerere.rikkahub.ui.components.room.AgentFace
import me.rerere.rikkahub.ui.components.room.RingPresence
import me.rerere.rikkahub.ui.components.room.roomPhaseText
import me.rerere.rikkahub.ui.hooks.LocalMotionHeld
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.theme.AgentColors
import me.rerere.rikkahub.ui.theme.AgentInk
import me.rerere.rikkahub.ui.theme.Kiln
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.appSurfaces
import kotlin.uuid.Uuid

/**
 * The drawer's Team section: the current assistant's teammates (its sub-agents) in his own order,
 * each with its face in its colour, its name and the line the main agent routes on. While one
 * works, in any chat, its ring orbits and a softly pulsing dot says what it is doing ("Searching
 * the web"); a teammate he turned off reads "Off". With nobody on the team it is one quiet row
 * that starts the add sheet. Switching assistants crossfades the section to the new team.
 */
@Composable
fun DrawerSubAgentsSection(
    ownerId: Uuid,
    roster: List<SubAgentProfile>,
    live: StateFlow<Map<String, MemberLive>>,
    onOpen: (SubAgentProfile) -> Unit,
    onAdd: () -> Unit,
    modifier: Modifier = Modifier,
    /** The side panel is open: teammates at rest turn slowly. False holds them still (no frame loop). */
    visible: Boolean = false,
) {
    val members by live.collectAsStateWithLifecycle()
    val reduced = rememberReducedMotion()
    val working = remember(members, roster) { SubAgentRosterOps.workingIds(members, roster) }
    // The soft accent: primary at label size on the card was just under 4.5:1 (as in Rooms).
    val accent = MaterialTheme.appSurfaces.onAccentContainer
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 10.dp),
        ) {
            Text(
                text = stringResource(R.string.subagent_roster_section),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { heading() },
            )
            if (working.isNotEmpty()) {
                Text(
                    text = " · " + pluralStringResource(R.plurals.subagent_roster_working, working.size, working.size),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.weight(1f))
            val addLabel = stringResource(R.string.subagent_roster_add_label)
            Surface(
                onClick = onAdd,
                shape = CircleShape,
                color = Color.Transparent,
                modifier = Modifier.semantics { contentDescription = addLabel },
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Icon(HugeIcons.Add01, contentDescription = null, modifier = Modifier.size(14.dp), tint = accent)
                    Text(
                        text = stringResource(R.string.subagent_roster_add),
                        style = MaterialTheme.typography.labelMedium,
                        color = accent,
                    )
                }
            }
        }
        AnimatedContent(
            targetState = RosterView(ownerId, roster),
            contentKey = { it.ownerId },
            transitionSpec = {
                if (reduced) {
                    EnterTransition.None togetherWith ExitTransition.None
                } else {
                    fadeIn(tween(TEAM_SWITCH_MS)) togetherWith fadeOut(tween(TEAM_SWITCH_MS))
                }
            },
            label = "teamSwitch",
        ) { view ->
            // Closed, the panel stays composed: its rings, dots and sculptures hold still (no
            // frame loop) and show where each run stands the moment it opens.
            CompositionLocalProvider(LocalMotionHeld provides !visible) {
                TeamRows(view = view, members = members, working = working, onOpen = onOpen, onAdd = onAdd, visible = visible)
            }
        }
    }
}

/** One assistant's team, the unit the section crossfades between. */
private data class RosterView(val ownerId: Uuid, val roster: List<SubAgentProfile>)

@Composable
private fun TeamRows(
    view: RosterView,
    members: Map<String, MemberLive>,
    working: Set<Uuid>,
    onOpen: (SubAgentProfile) -> Unit,
    onAdd: () -> Unit,
    visible: Boolean,
) {
    val roster = view.roster
    var expanded by rememberSaveable(view.ownerId) { mutableStateOf(false) }
    val inks = rememberTeammateInks(roster)
    if (roster.isEmpty()) {
        EmptyTeamRow(onAdd = onAdd)
        return
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        SubAgentRosterOps.visibleRows(roster, expanded, working).forEach { profile ->
            TeammateRow(
                profile = profile,
                ink = inks.getValue(profile.id),
                runs = SubAgentRosterOps.liveRunsOf(members, profile.id),
                onClick = { onOpen(profile) },
                visible = visible,
            )
        }
        if (roster.size > SubAgentRosterOps.FOLDED_ROWS) {
            Surface(
                onClick = { expanded = !expanded },
                color = Color.Transparent,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.padding(horizontal = 4.dp),
            ) {
                Text(
                    text = if (expanded) {
                        stringResource(R.string.room_drawer_show_fewer)
                    } else {
                        stringResource(R.string.subagent_roster_show_all, roster.size)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                )
            }
        }
    }
}

/** A teammate: face and ring, name in its colour, what it is good at; on the right what it is doing now, or "Off". */
@Composable
private fun TeammateRow(
    profile: SubAgentProfile,
    ink: AgentInk,
    runs: List<MemberLive>,
    onClick: () -> Unit,
    visible: Boolean,
) {
    val running = runs.firstOrNull()
    Surface(
        onClick = onClick,
        color = Color.Transparent,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.padding(horizontal = 4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
        ) {
            TeammateFace(
                name = profile.name,
                avatar = profile.avatar,
                ink = ink,
                presence = teammateRingPresence(running?.state),
                dimmed = !profile.enabled,
                look = profile.look,
                image = profile.image,
                visible = visible,
            )
            Spacer(Modifier.size(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = profile.name,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = if (profile.enabled) ink.ink else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    when {
                        running != null -> Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .padding(start = 8.dp)
                                .widthIn(max = LIVE_LABEL_MAX),
                        ) {
                            LiveDot()
                            Spacer(Modifier.size(5.dp))
                            Text(
                                text = teammateActivity(running) + if (runs.size > 1) " ×${runs.size}" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        !profile.enabled -> Text(
                            text = stringResource(R.string.subagent_roster_off),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
                if (profile.description.isNotBlank()) {
                    Text(
                        text = profile.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** No team yet: one quiet row, a dashed empty face and what a teammate is for. */
@Composable
private fun EmptyTeamRow(onAdd: () -> Unit) {
    val outline = MaterialTheme.colorScheme.outline
    Surface(
        onClick = onAdd,
        color = Color.Transparent,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.padding(horizontal = 4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(FACE_SIZE)) {
                Canvas(modifier = Modifier.size(FACE_SIZE)) {
                    val stroke = 1.dp.toPx()
                    drawCircle(
                        color = outline,
                        radius = (size.minDimension - stroke) / 2f,
                        style = Stroke(width = stroke, pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))),
                    )
                }
                Icon(
                    HugeIcons.Add01,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.size(10.dp))
            Text(
                text = stringResource(R.string.subagent_roster_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// ---- shared by the section and its sheets ----

/** Each teammate's colour on this roster: his pick, else its own, never two alike. */
@Composable
internal fun rememberTeammateInks(roster: List<SubAgentProfile>): Map<Uuid, AgentInk> {
    val dark = LocalDarkMode.current
    return remember(roster, dark) {
        AgentColors.assign(roster.map { it.id to it.accent }).mapValues { (_, kiln) -> AgentColors.ink(kiln, dark) }
    }
}

/** The colour of one teammate seen on its own (the sheet's preview): his pick, else its own. */
@Composable
internal fun teammateInk(profile: SubAgentProfile): AgentInk {
    val dark = LocalDarkMode.current
    val kiln = Kiln.fromWire(profile.accent) ?: AgentColors.autoKiln(profile.id)
    return remember(kiln, dark) { AgentColors.ink(kiln, dark) }
}

/** What a teammate's ring shows for where its run stands. */
internal fun teammateRingPresence(state: MemberState?): RingPresence = when (state) {
    null -> RingPresence.IDLE
    MemberState.QUEUED -> RingPresence.QUEUED
    MemberState.THINKING -> RingPresence.THINKING
    MemberState.TOOL, MemberState.WRITING -> RingPresence.WORKING
    MemberState.NEEDS_YOU -> RingPresence.NEEDS_YOU
    MemberState.FAILED -> RingPresence.FAILED
    MemberState.DONE, MemberState.REACTED -> RingPresence.DONE
    MemberState.PASSED, MemberState.STOPPED -> RingPresence.IDLE
}

/** What a working teammate is doing, in his words: the run's own line, else its state. */
@Composable
internal fun teammateActivity(member: MemberLive): String {
    return when (member.state) {
        MemberState.QUEUED -> stringResource(R.string.subagent_roster_state_queued)
        MemberState.NEEDS_YOU -> stringResource(R.string.subagent_roster_state_needs_you)
        // While a tool runs the engine gives its name; roomPhaseText says it in his words.
        else -> roomPhaseText(member.state, member.activity?.takeIf { it.isNotBlank() })
    }
}

/**
 * A teammate's face ([AgentFace]: its picture or its sculpture, inside its ring). [avatar] is a
 * legacy emoji, never drawn: it only picks an old template's look. [visible]: on screen where
 * faces turn slowly at rest. Decorative: the name beside it is what TalkBack reads.
 */
@Composable
internal fun TeammateFace(
    name: String,
    avatar: String?,
    ink: AgentInk,
    modifier: Modifier = Modifier,
    size: Dp = FACE_SIZE,
    presence: RingPresence = RingPresence.IDLE,
    dimmed: Boolean = false,
    look: TeammateLook? = null,
    image: String? = null,
    visible: Boolean = false,
) {
    val source = remember(name, look, image, avatar) { teammateFaceSource(name, look, image, avatar) }
    AgentFace(
        name = name,
        source = source,
        ink = ink,
        size = size,
        presence = presence,
        // One he turned off rests, dimmed.
        visible = visible && !dimmed,
        modifier = modifier.alpha(if (dimmed) DIMMED_ALPHA else 1f),
    )
}

/** The live mark: a small terracotta dot breathing softly; still with animations off. */
@Composable
internal fun LiveDot(modifier: Modifier = Modifier) {
    val reduced = rememberReducedMotion()
    val alpha = if (reduced) {
        1f
    } else {
        val transition = rememberInfiniteTransition(label = "teamLiveDot")
        transition.animateFloat(
            initialValue = DOT_LOW,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(DOT_BREATH_MS, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "teamLiveDotAlpha",
        ).value
    }
    Box(
        modifier = modifier
            .size(7.dp)
            .graphicsLayer { this.alpha = alpha }
            .background(MaterialTheme.colorScheme.primary, CircleShape),
    )
}

private val FACE_SIZE = 30.dp
private val LIVE_LABEL_MAX = 132.dp
private const val TEAM_SWITCH_MS = 200
private const val DOT_BREATH_MS = 900
private const val DOT_LOW = 0.35f
private const val DIMMED_ALPHA = 0.5f

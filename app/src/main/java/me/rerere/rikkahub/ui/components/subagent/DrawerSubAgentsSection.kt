package me.rerere.rikkahub.ui.components.subagent

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.subagent.MemberLive
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.subagent.TeammateLook
import me.rerere.rikkahub.subagent.teammateFaceSource
import me.rerere.rikkahub.ui.components.room.AgentFace
import me.rerere.rikkahub.ui.components.room.RingPresence
import me.rerere.rikkahub.ui.components.room.roomPhaseText
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.theme.AgentColors
import me.rerere.rikkahub.ui.theme.AgentInk
import me.rerere.rikkahub.ui.theme.Kiln
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import kotlin.uuid.Uuid

// ---- the crew's faces and live marks: the drawer's Crew section (DrawerCrewSection) and the sheets ----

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
private const val DOT_BREATH_MS = 900
private const val DOT_LOW = 0.35f
private const val DIMMED_ALPHA = 0.5f

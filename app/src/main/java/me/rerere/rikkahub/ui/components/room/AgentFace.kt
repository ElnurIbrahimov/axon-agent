package me.rerere.rikkahub.ui.components.room

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.subagent.TeammateFaceSource
import me.rerere.rikkahub.subagent.TeammateLook
import me.rerere.rikkahub.subagent.teammateFaceSource
import me.rerere.rikkahub.ui.components.subagent.SculptureDisc
import me.rerere.rikkahub.ui.components.subagent.SculptureMotion
import me.rerere.rikkahub.ui.components.subagent.TeammatePicture
import me.rerere.rikkahub.ui.components.subagent.sculptureMotion
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.theme.AgentColors
import me.rerere.rikkahub.ui.theme.AgentInk
import me.rerere.rikkahub.ui.theme.Kiln
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import kotlin.uuid.Uuid

/**
 * An agent's face, the same wherever it shows: a room member (an assistant) or a teammate. Its
 * picture when it has one (its sculpture if the file will not load), else its ceramic sculpture
 * glazed in [ink]'s kiln, inside a ring of that colour showing where its turn stands ([ringed]
 * false: the face alone, full size).
 *
 * The sculpture turns while the agent thinks, uses a tool or writes; pulses, then holds still,
 * when it needs him; eases back to rest when done; a passed member dims. At rest it is still,
 * unless [visible]: the face is on screen where faces turn slowly (the side panel open, the room's
 * strip showing). Pass false wherever that is not known, so no frame loop runs for a face nobody
 * sees. Still with reduced motion. Decorative: the name beside it is what TalkBack reads.
 */
@Composable
fun AgentFace(
    name: String,
    source: TeammateFaceSource,
    ink: AgentInk,
    modifier: Modifier = Modifier,
    size: Dp = FACE_DEFAULT,
    presence: RingPresence = RingPresence.IDLE,
    visible: Boolean = false,
    ringed: Boolean = true,
) {
    val turning = faceTurnsAtRest(visible, rememberReducedMotion(), presence)
    val (ring, gap) = if (ringed) faceRing(size) else 0.dp to 0.dp
    val inner = size - (ring + gap) * 2
    AgentRing(ink = ink.takeIf { ringed }, presence = presence, size = size, ring = ring, gap = gap, modifier = modifier) {
        when (source) {
            is TeammateFaceSource.Sculpture -> SculptureDisc(name, source, ink.kiln, presence, inner, turning = turning)
            is TeammateFaceSource.Image -> TeammatePicture(name, source, ink, presence, inner, turning = turning)
        }
    }
}

/** A room member's face: its picture or sculpture, in its room colour. */
@Composable
fun AgentFace(
    peer: RoomPeer,
    modifier: Modifier = Modifier,
    size: Dp = FACE_DEFAULT,
    presence: RingPresence = RingPresence.IDLE,
    visible: Boolean = false,
    ringed: Boolean = true,
) {
    AgentFace(peer.name, peer.face, peer.ink, modifier, size, presence, visible, ringed)
}

/**
 * An assistant's face outside a room's roster (picking members, a room's settings): ringed in
 * [ink], its room colour, when it has one; else its own colour and no ring, in the same place.
 */
@Composable
fun AssistantFace(assistant: Assistant, ink: AgentInk?, size: Dp, modifier: Modifier = Modifier) {
    val dark = LocalDarkMode.current
    val source = remember(assistant.name, assistant.avatar, assistant.look) {
        assistantFaceSource(assistant.name, assistant.avatar, assistant.look)
    }
    if (ink != null) {
        AgentFace(name = assistant.name, source = source, ink = ink, size = size, modifier = modifier)
        return
    }
    val own = remember(assistant.id, assistant.accent, dark) { AgentColors.ink(ownKiln(assistant.id, assistant.accent), dark) }
    val (ring, gap) = faceRing(size)
    Box(contentAlignment = Alignment.Center, modifier = modifier.size(size)) {
        AgentFace(name = assistant.name, source = source, ink = own, size = size - (ring + gap) * 2, ringed = false)
    }
}

/**
 * An assistant's face: its picture, else the sculpture of [look] or the one its name grows. An
 * emoji is never drawn, and never read as an old teammate template's.
 */
fun assistantFaceSource(name: String, avatar: Avatar, look: TeammateLook?): TeammateFaceSource =
    teammateFaceSource(name, look, image = (avatar as? Avatar.Image)?.url, avatar = null)

/** An agent's own colour seen on its own, not yet in a room: his pick, else its own. */
fun ownKiln(id: Uuid, accent: String?): Kiln = Kiln.fromWire(accent) ?: AgentColors.autoKiln(id)

/**
 * Whether a face at rest turns slowly: only while [visible] (on screen where faces turn), never
 * with reduced motion, and only at rest or settling after done. Needs-you pulses and then holds,
 * a pass or a failure holds still; a working face has its own, quicker turn.
 */
fun faceTurnsAtRest(visible: Boolean, reduced: Boolean, presence: RingPresence): Boolean {
    if (!visible || reduced) return false
    val motion = sculptureMotion(presence)
    return motion == SculptureMotion.REST || motion == SculptureMotion.SETTLING
}

/** The ring's width and its gap to the face, for a face [size] across. */
fun faceRing(size: Dp): Pair<Dp, Dp> = when {
    size >= 40.dp -> 2.dp to 1.dp
    size >= 26.dp -> 1.5.dp to 1.dp
    else -> 1.dp to 0.5.dp
}

private val FACE_DEFAULT = 28.dp

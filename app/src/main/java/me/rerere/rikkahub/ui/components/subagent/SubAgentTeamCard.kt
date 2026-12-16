package me.rerere.rikkahub.ui.components.subagent

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.subagent.MemberLive
import me.rerere.rikkahub.subagent.SubAgentLive
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.subagent.SubAgentRegistry
import me.rerere.rikkahub.subagent.SubAgentRun
import me.rerere.rikkahub.subagent.TeammateFaceSource
import me.rerere.rikkahub.subagent.TeammateLook
import me.rerere.rikkahub.subagent.teammateFaceSource
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.room.AgentRing
import me.rerere.rikkahub.ui.components.room.RingPresence
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.rememberAppHaptics
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.pages.runs.subAgentChildConversationId
import me.rerere.rikkahub.ui.theme.AgentColors
import me.rerere.rikkahub.ui.theme.AgentInk
import me.rerere.rikkahub.ui.theme.AppMotion
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.navigateToChatPage
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

/*
 * The team at work, in the chat: one card per dispatch, one lane per member. It reads the live bus
 * (SubAgentLive) by the dispatch's call id, then the registry, then the envelope the call
 * returned, then the ledger after a restart, so a finished or background team reads the same as
 * one still running. Every animation goes through AppMotion and holds still with animations off.
 */

/**
 * Every crew's seats (B7): the shared library became seats on the leads, so a member an old
 * transcript names (its run carries the old library id, or only its name) is found wherever its
 * seat is now.
 */
internal fun Settings.everySeat(): List<SubAgentProfile> = assistants.flatMap { it.subAgents }

/**
 * The face every crew card, approval and log draws for [name] ([agentId] when the run carries
 * it): [roster] first (the lead's own crew), then every crew's seats ([everySeat]). The one
 * lookup all of them use.
 */
internal fun Settings.crewFace(name: String, agentId: String?, roster: List<SubAgentProfile>, dark: Boolean): MemberFace =
    faceOf(name, agentId, roster, everySeat(), dark)

/** A member's face: its picture or its sculpture, in its own colour. [emoji]: a legacy emoji, never drawn; it only picks an old template's look. */
data class MemberFace(val name: String, val emoji: String?, val ink: AgentInk, val look: TeammateLook? = null, val image: String? = null)

internal fun faceOf(
    name: String,
    agentId: String?,
    roster: List<SubAgentProfile>,
    shared: List<SubAgentProfile>,
    dark: Boolean,
): MemberFace {
    val profile = profileFor(agentId, name, roster, shared)
    return MemberFace(
        name = name,
        emoji = profile?.avatar?.trim()?.takeIf { it.isNotEmpty() },
        ink = AgentColors.ink(kilnFor(profile, name), dark),
        look = profile?.look,
        image = profile?.image,
    )
}

/**
 * The live team card of an approved `subagent_dispatch`: drawn in the reply as a content block,
 * never folded into the steps.
 */
@Composable
fun SubAgentTeamCard(
    tool: UIMessagePart.Tool,
    assistant: Assistant?,
    generationActive: Boolean,
    modifier: Modifier = Modifier,
    onClickCitation: (String) -> Unit = {},
) {
    val registry: SubAgentRegistry = koinInject()
    val ledgerRepo: AgentRunRepository = koinInject()
    val callId = tool.toolCallId
    val briefs = remember(tool.input) { teamBriefsOf(tool.inputAsJson()) }
    val envelope = remember(tool.output) { parseTeamEnvelope(tool.output) }
    val memberIds = remember(envelope) { envelope?.members?.mapNotNull { it.id }?.toSet().orEmpty() }

    val liveFlow = remember(callId, memberIds) {
        SubAgentLive.members.map { liveOfCall(it, callId, memberIds) }.distinctUntilChanged()
    }
    val liveStart = remember(callId, memberIds) { liveOfCall(liveNow(), callId, memberIds) }
    val live by liveFlow.collectAsStateWithLifecycle(initialValue = liveStart)
    val runsFlow = remember(registry, callId, memberIds) {
        registry.runs.map { runsOfCall(it, callId, memberIds) }.distinctUntilChanged()
    }
    val runsStart = remember(registry, callId, memberIds) { runsOfCall(runsNow(registry), callId, memberIds) }
    val runs by runsFlow.collectAsStateWithLifecycle(initialValue = runsStart)

    // Ended with no result and nothing running for it (the app closed mid-call): it stopped.
    val interrupted = tool.output.isEmpty() && !generationActive && live.isEmpty() && runs.isEmpty()
    val memoryView = remember(briefs, envelope, live, runs, interrupted) {
        buildTeamView(briefs, envelope, live, runs, interrupted)
    }
    val known = remember(live, runs) { (live.map { it.runId } + runs.map { it.id }).toSet() }
    val lookUp = remember(memoryView, known) { lanesToLookUp(memoryView, known) }
    val ledger by produceState(emptyMap<String, AgentRun>(), lookUp) {
        value = if (lookUp.isEmpty()) {
            emptyMap()
        } else {
            withContext(Dispatchers.IO) {
                lookUp.mapNotNull { id ->
                    ledgerRepo.getByDomainId(AgentRunKind.SubAgent, id, limit = 1).firstOrNull()?.let { id to it }
                }.toMap()
            }
        }
    }
    val view = remember(memoryView, ledger) { applyLedger(memoryView, ledger) { subAgentChildConversationId(it) } }

    val settings = LocalSettings.current
    val roster = (assistant ?: settings.getCurrentAssistant()).subAgents
    TeamCard(
        view = view,
        roster = roster,
        onStop = { lane -> lane.runId?.let { registry.requestCancel(it) } },
        onStopAll = {
            view.lanes.filter { !it.terminal }.mapNotNull { it.runId }.forEach { registry.requestCancel(it) }
        },
        onClickCitation = onClickCitation,
        modifier = modifier,
    )
}

/**
 * A background team's join message (one typed part per member) as the same card, finished.
 * [headline] names it; null reads "Team finished".
 */
@Composable
fun SubAgentResultCard(
    results: List<UIMessagePart.SubAgentResult>,
    headline: String?,
    modifier: Modifier = Modifier,
    onClickCitation: (String) -> Unit = {},
) {
    val registry: SubAgentRegistry = koinInject()
    val ids = remember(results) { results.map { it.runId }.toSet() }
    val liveFlow = remember(ids) { SubAgentLive.members.map { all -> all.filterKeys { it in ids } }.distinctUntilChanged() }
    val liveStart = remember(ids) { liveNow().filterKeys { it in ids } }
    val live by liveFlow.collectAsStateWithLifecycle(initialValue = liveStart)
    val runsFlow = remember(registry, ids) { registry.runs.map { all -> all.filterKeys { it in ids } }.distinctUntilChanged() }
    val runsStart = remember(registry, ids) { runsNow(registry).filterKeys { it in ids } }
    val runs by runsFlow.collectAsStateWithLifecycle(initialValue = runsStart)
    val view = remember(results, live, runs) { TeamView(lanes = resultLanes(results, live, runs)) }

    val settings = LocalSettings.current
    val requester = results.firstNotNullOfOrNull { it.requester }
    val roster = settings.assistants.firstOrNull { it.id.toString() == requester }?.subAgents
        ?: settings.getCurrentAssistant().subAgents
    TeamCard(
        view = view,
        roster = roster,
        onStop = null,
        onStopAll = null,
        onClickCitation = onClickCitation,
        modifier = modifier,
        headline = headline ?: stringResource(R.string.subagent_team_finished),
    )
}

@Composable
private fun TeamCard(
    view: TeamView,
    roster: List<SubAgentProfile>,
    onStop: ((TeamLane) -> Unit)?,
    onStopAll: (() -> Unit)?,
    onClickCitation: (String) -> Unit,
    modifier: Modifier = Modifier,
    headline: String? = null,
) {
    val haptics = rememberAppHaptics()
    val nav = LocalNavController.current
    val dark = LocalDarkMode.current
    val running = view.running
    val nowMs = rememberNowMs(running)
    val fallbackName = stringResource(R.string.subagent_team_member_fallback)
    val settings = LocalSettings.current
    val faces = remember(view.lanes, roster, settings.assistants, dark, fallbackName) {
        view.lanes.associate { lane -> lane.key to settings.crewFace(lane.name.ifBlank { fallbackName }, lane.agentId, roster, dark) }
    }
    // The finish beat: one confirm when the last member lands while the card is on screen.
    var wasRunning by remember { mutableStateOf(running) }
    LaunchedEffect(running) {
        if (wasRunning && !running && view.lanes.isNotEmpty()) haptics.confirm()
        wasRunning = running
    }

    AppCard(modifier = modifier, contentPadding = PaddingValues(0.dp)) {
        TeamHeader(
            view = view,
            faces = view.lanes.mapNotNull { faces[it.key] },
            nowMs = nowMs,
            headline = headline,
            onStopAll = onStopAll?.takeIf { running && view.lanes.any { !it.terminal && it.runId != null } }?.let { stop ->
                {
                    haptics.reject()
                    stop()
                }
            },
        )
        view.error?.let { error ->
            Text(
                text = stringResource(R.string.subagent_team_couldnt_start, firstSentence(error, maxChars = 220)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 10.dp),
            )
        }
        if (view.lanes.isNotEmpty()) {
            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.appSurfaces.hairline)
        }
        AnimatedLanes(view.lanes) { lane, first ->
            val face = faces[lane.key] ?: settings.crewFace(lane.name.ifBlank { fallbackName }, lane.agentId, roster, dark)
            if (!first) {
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = MaterialTheme.appSurfaces.hairline,
                    modifier = Modifier.padding(start = LANE_TEXT_START),
                )
            }
            LaneRow(
                lane = lane,
                face = face,
                nowMs = nowMs,
                onStop = onStop?.takeIf { !lane.terminal && lane.runId != null }?.let { stop ->
                    {
                        haptics.reject()
                        stop(lane)
                    }
                },
                onOpen = lane.childConversationId?.let(::parseUuid)?.let { child -> { navigateToChatPage(nav, child) } },
                onClickCitation = onClickCitation,
            )
        }
        if (!running && view.lanes.isNotEmpty()) {
            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.appSurfaces.hairline)
            TeamFooter(view = view, nowMs = nowMs)
        }
    }
}

/** What is live right now: the first frame draws from it, then the flows take over. */
private fun liveNow(): Map<String, MemberLive> = SubAgentLive.members.value

private fun runsNow(registry: SubAgentRegistry): Map<String, SubAgentRun> = registry.runs.value

private fun parseUuid(raw: String): Uuid? = try {
    Uuid.parse(raw)
} catch (notAnId: IllegalArgumentException) {
    null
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

// ---- header and footer ----

@Composable
private fun TeamHeader(
    view: TeamView,
    faces: List<MemberFace>,
    nowMs: Long,
    headline: String?,
    onStopAll: (() -> Unit)?,
) {
    val running = view.running
    val counts = view.counts()
    val lead = headline ?: stringResource(
        if (view.lanes.size == 1) R.string.subagent_team_member_fallback else R.string.subagent_team_title,
    )
    val countParts = buildList {
        if (counts.working > 0) add(pluralStringResource(R.plurals.subagent_team_working, counts.working, counts.working))
        if (counts.needsYou > 0) add(pluralStringResource(R.plurals.subagent_team_needs_you, counts.needsYou, counts.needsYou))
        if (counts.queued > 0) add(pluralStringResource(R.plurals.subagent_team_queued, counts.queued, counts.queued))
        if (counts.done > 0) add(pluralStringResource(R.plurals.subagent_team_done, counts.done, counts.done))
    }
    val title = if (running && countParts.isNotEmpty() && headline == null) "$lead · ${countParts.joinToString(", ")}" else lead
    val tokens = view.tokens()
    val meta = if (running) {
        listOfNotNull(
            teamSeconds(view, nowMs)?.let(::clockLabel),
            tokens.takeIf { it > 0 }?.let {
                pluralStringResource(R.plurals.subagent_team_tokens, it.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), compactTokens(it))
            },
            view.costUsd()?.let(::teamCostLabel),
        ).joinToString(" · ")
    } else {
        ""
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FaceStack(faces)
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (meta.isNotEmpty()) {
                Text(
                    text = meta,
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (onStopAll != null) {
            AppQuietButton(onClick = onStopAll, contentPadding = PaddingValues(horizontal = 10.dp)) {
                Icon(HugeIcons.StopCircle, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.subagent_team_stop_all), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

/** Up to four faces, overlapped, edged in the card colour. */
@Composable
private fun FaceStack(faces: List<MemberFace>) {
    if (faces.isEmpty()) return
    val edge = MaterialTheme.appSurfaces.card
    Row(horizontalArrangement = Arrangement.spacedBy((-7).dp), modifier = Modifier.clearAndSetSemantics {}) {
        faces.take(MAX_STACKED_FACES).forEach { face ->
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .border(1.5.dp, edge, CircleShape)
                    .padding(1.5.dp),
            ) {
                FaceDisc(face = face, size = 21.dp)
            }
        }
    }
}

@Composable
private fun TeamFooter(view: TeamView, nowMs: Long) {
    val counts = view.counts()
    val parts = buildList {
        if (counts.done > 0) add(pluralStringResource(R.plurals.subagent_team_done, counts.done, counts.done))
        if (counts.failed > 0) add(pluralStringResource(R.plurals.subagent_team_failed, counts.failed, counts.failed))
        if (counts.stopped > 0) add(pluralStringResource(R.plurals.subagent_team_stopped, counts.stopped, counts.stopped))
    }
    val line = listOfNotNull(
        parts.joinToString(", ").takeIf { it.isNotEmpty() },
        teamSeconds(view, nowMs)?.let(::durationLabel),
        view.costUsd()?.let(::teamCostLabel),
    ).joinToString(" · ")
    if (line.isEmpty()) return
    Text(
        text = line,
        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
    )
}

// ---- lanes ----

/**
 * Lanes that arrive slide open, lanes that leave fold away in place; the ones already there when
 * the card first draws (scrolling back to a finished team) do not animate.
 */
@Composable
private fun AnimatedLanes(lanes: List<TeamLane>, content: @Composable (lane: TeamLane, first: Boolean) -> Unit) {
    val motion = AppMotion.current
    val currentKeys = lanes.map { it.key }
    val current = currentKeys.toSet()
    val firstKeys = remember { current }
    var drawnKeys by remember { mutableStateOf(currentKeys) }
    // The last value of every lane drawn, so one that left can fold away showing what it was.
    val lastSeen = remember { HashMap<String, TeamLane>() }
    lanes.forEach { lastSeen[it.key] = it }
    val order = mergeLaneOrder(drawnKeys, currentKeys)
    SideEffect { if (drawnKeys != order) drawnKeys = order }
    Column(modifier = Modifier.fillMaxWidth()) {
        order.forEachIndexed { index, laneKey ->
            val lane = lastSeen[laneKey]
            if (lane != null) {
                key(laneKey) {
                    val visible = laneKey in current
                    val state = remember { MutableTransitionState(laneKey in firstKeys) }
                    LaunchedEffect(visible) { state.targetState = visible }
                    AnimatedVisibility(
                        visibleState = state,
                        enter = fadeIn(motion.effects()) + expandVertically(motion.spatial(), expandFrom = Alignment.Top),
                        exit = fadeOut(motion.fastEffects()) + shrinkVertically(motion.spatial(), shrinkTowards = Alignment.Top),
                    ) {
                        Column { content(lane, index == 0) }
                    }
                    if (!visible && state.isIdle && !state.currentState) {
                        LaunchedEffect(Unit) {
                            drawnKeys = drawnKeys - laneKey
                            lastSeen.remove(laneKey)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LaneRow(
    lane: TeamLane,
    face: MemberFace,
    nowMs: Long,
    onStop: (() -> Unit)?,
    onOpen: (() -> Unit)?,
    onClickCitation: (String) -> Unit,
) {
    val motion = AppMotion.current
    var expanded by rememberSaveable(lane.key) { mutableStateOf(false) }
    val working = lane.state.working
    // A working lane breathes: a faint wash of its colour, slowly in and out.
    val wash: State<Float> = if (working && !motion.reduced) {
        rememberInfiniteTransition(label = "laneBreath").animateFloat(
            initialValue = BREATH_LOW,
            targetValue = BREATH_HIGH,
            animationSpec = infiniteRepeatable(tween(BREATH_MS, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "laneBreathAlpha",
        )
    } else {
        rememberUpdatedState(if (working) BREATH_STILL else 0f)
    }
    val ink = face.ink.ink
    val stateText = laneStateText(lane)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                val alpha = wash.value
                if (alpha > 0f) drawRect(ink.copy(alpha = alpha))
            }
            .clickable { expanded = !expanded }
            .semantics { stateDescription = stateText }
            .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp)
            .animateContentSize(motion.spatial()),
        verticalAlignment = Alignment.Top,
    ) {
        SubAgentFace(face = face, state = lane.state, size = FACE_SIZE)
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // The name first; the brief's label takes what room is left.
                Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = face.name,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    lane.label?.let { label ->
                        Text(
                            text = " · $label",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                StateChip(state = lane.state, text = stateText, ink = face.ink)
            }
            AnimatedContent(
                targetState = lane.terminal,
                transitionSpec = {
                    (fadeIn(motion.effects()) togetherWith fadeOut(motion.fastEffects())).using(SizeTransform(clip = false))
                },
                label = "laneBody",
            ) { done ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (done) {
                        DoneBody(lane = lane, nowMs = nowMs, expanded = expanded, onOpen = onOpen)
                    } else {
                        RunningBody(lane = lane, ink = ink, nowMs = nowMs)
                    }
                }
            }
            if (expanded) {
                ExpandedBody(lane = lane, onClickCitation = onClickCitation)
            }
        }
        if (onStop != null) {
            IconButton(onClick = onStop, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = HugeIcons.StopCircle,
                    contentDescription = stringResource(R.string.subagent_team_stop_member, face.name),
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (onOpen != null && !lane.terminal) {
            IconButton(onClick = onOpen, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = HugeIcons.ArrowRight01,
                    contentDescription = stringResource(R.string.subagent_team_open_member, face.name),
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun RunningBody(lane: TeamLane, ink: Color, nowMs: Long) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum")
    val total = lane.planTotal ?: 0
    val seconds = laneSeconds(lane, nowMs)?.takeIf { lane.state != MemberState.QUEUED }
    if (total > 0 || lane.steps > 0 || seconds != null) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (total > 0) {
                val done = (lane.planDone ?: 0).coerceIn(0, total)
                PlanSegments(done = done, total = total, ink = ink)
                Text("$done/$total", style = small, color = muted)
            } else if (lane.steps > 0) {
                Text(stringResource(R.string.subagent_team_step, lane.steps), style = small, color = muted)
            }
            seconds?.let { Text(clockLabel(it), style = small, color = muted) }
        }
    }
    when {
        lane.tail.isNotBlank() -> LiveTail(liveTailText(lane.tail))
        lane.state == MemberState.QUEUED -> Text(
            text = lane.brief?.let { firstSentence(it, maxChars = 90) } ?: stringResource(R.string.subagent_team_starting),
            style = MaterialTheme.typography.bodySmall,
            color = muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** The newest words, two lines at most, the older line fading out above. */
@Composable
private fun LiveTail(text: String) {
    val style = MaterialTheme.typography.bodySmall
    val lineHeight = if (style.lineHeight.isSp) style.lineHeight else style.fontSize * 1.35f
    val twoLines = with(LocalDensity.current) { (lineHeight * 2).toDp() }
    var lines by remember { mutableIntStateOf(1) }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = twoLines)
            .clipToBounds()
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                if (lines > 1) {
                    drawRect(
                        brush = Brush.verticalGradient(0f to Color.Black.copy(alpha = TAIL_FADE_TOP), 0.55f to Color.Black),
                        blendMode = BlendMode.DstIn,
                    )
                }
            },
        contentAlignment = Alignment.BottomStart,
    ) {
        Text(
            text = text,
            style = style,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            onTextLayout = { lines = it.lineCount },
            modifier = Modifier.wrapContentHeight(align = Alignment.Bottom, unbounded = true),
        )
    }
}

@Composable
private fun DoneBody(lane: TeamLane, nowMs: Long, expanded: Boolean, onOpen: (() -> Unit)?) {
    val failedOnly = lane.result == null && lane.error != null
    val summary = (lane.result ?: lane.error ?: lane.tail.takeIf { it.isNotBlank() })?.let { firstSentence(it) }
    if (!summary.isNullOrEmpty() && !(expanded && lane.result != null)) {
        Text(
            text = summary,
            style = MaterialTheme.typography.bodySmall,
            color = if (failedOnly) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
    val evidence = evidenceOf(lane)
    val seconds = laneSeconds(lane, nowMs)
    if (evidence == null && seconds == null && onOpen == null) return
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        evidence?.let { EvidenceChip(it) }
        seconds?.let {
            Text(
                text = durationLabel(it),
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.weight(1f))
        if (onOpen != null) {
            AppQuietButton(
                onClick = onOpen,
                accent = true,
                contentPadding = PaddingValues(horizontal = 8.dp),
                modifier = Modifier.height(32.dp),
            ) {
                Text(stringResource(R.string.subagent_team_open), style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.width(2.dp))
                Icon(HugeIcons.ArrowRight01, contentDescription = null, modifier = Modifier.size(14.dp))
            }
        }
    }
}

/** A tapped lane: the brief it was given and, once done, its whole report. */
@Composable
private fun ExpandedBody(lane: TeamLane, onClickCitation: (String) -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(top = 4.dp)) {
        lane.brief?.let { brief ->
            Text(stringResource(R.string.subagent_team_brief), style = MaterialTheme.typography.labelSmall, color = muted)
            Text(brief, style = MaterialTheme.typography.bodySmall, color = muted, maxLines = 8, overflow = TextOverflow.Ellipsis)
        }
        if (lane.terminal) {
            lane.result?.let { result ->
                Text(stringResource(R.string.subagent_team_report), style = MaterialTheme.typography.labelSmall, color = muted)
                ProvideTextStyle(MaterialTheme.typography.bodySmall) {
                    MarkdownBlock(content = result, onClickCitation = onClickCitation)
                }
            }
            lane.error?.takeIf { lane.result != null || it.length > MAX_SHORT_ERROR }?.let { error ->
                Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun laneStateText(lane: TeamLane): String = when (lane.state) {
    MemberState.QUEUED -> stringResource(R.string.subagent_team_state_queued)
    MemberState.DONE, MemberState.REACTED -> stringResource(R.string.subagent_team_state_done)
    MemberState.FAILED -> stringResource(R.string.subagent_team_state_failed)
    MemberState.STOPPED, MemberState.PASSED -> stringResource(R.string.subagent_team_state_stopped)
    MemberState.NEEDS_YOU -> stringResource(R.string.subagent_team_state_needs_you)
    MemberState.THINKING -> stringResource(R.string.room_phase_thinking)
    MemberState.WRITING -> stringResource(R.string.room_phase_writing)
    // The engine gives the running tool's name; say it in his words ("Searching the web").
    MemberState.TOOL -> lane.activity?.let { me.rerere.rikkahub.ui.components.room.roomPhaseText(MemberState.TOOL, it) }
        ?: stringResource(R.string.subagent_team_state_working)
}

@Composable
private fun StateChip(state: MemberState, text: String, ink: AgentInk) {
    val motion = AppMotion.current
    val surfaces = MaterialTheme.appSurfaces
    val scheme = MaterialTheme.colorScheme
    val (fill, content) = when (state) {
        MemberState.THINKING, MemberState.TOOL, MemberState.WRITING -> ink.wash to ink.ink
        MemberState.DONE, MemberState.REACTED -> surfaces.success.copy(alpha = 0.12f) to surfaces.success
        MemberState.FAILED -> scheme.error.copy(alpha = 0.12f) to scheme.error
        MemberState.NEEDS_YOU -> surfaces.warning.copy(alpha = 0.14f) to surfaces.warning
        else -> scheme.surfaceContainerHigh to scheme.onSurfaceVariant
    }
    val fillColor by animateColorAsState(fill, motion.effects(), label = "chipFill")
    val textColor by animateColorAsState(content, motion.effects(), label = "chipText")
    Box(
        modifier = Modifier
            .widthIn(max = CHIP_MAX_WIDTH)
            .clip(CircleShape)
            .background(fillColor)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        AnimatedContent(
            targetState = text,
            transitionSpec = { (fadeIn(motion.effects()) togetherWith fadeOut(motion.fastEffects())).using(SizeTransform(clip = false)) },
            label = "chipText",
        ) { shown ->
            Text(
                text = shown,
                style = MaterialTheme.typography.labelSmall,
                color = textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The plan as segments in the member's colour: done ones filled (at most eight, scaled). */
@Composable
private fun PlanSegments(done: Int, total: Int, ink: Color) {
    val motion = AppMotion.current
    val shown = total.coerceAtMost(MAX_PLAN_SEGMENTS)
    val filled = if (total <= MAX_PLAN_SEGMENTS) done else done * shown / total
    Row(horizontalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.clearAndSetSemantics {}) {
        repeat(shown) { index ->
            val color by animateColorAsState(
                if (index < filled) ink else ink.copy(alpha = 0.18f),
                motion.effects(),
                label = "planSegment",
            )
            Box(
                modifier = Modifier
                    .size(width = 10.dp, height = 4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(color),
            )
        }
    }
}

@Composable
private fun EvidenceChip(evidence: Evidence) {
    val warn = evidence !is Evidence.Counts
    val color = if (warn) MaterialTheme.appSurfaces.warning else MaterialTheme.colorScheme.onSurfaceVariant
    val fill = if (warn) MaterialTheme.appSurfaces.warning.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surfaceContainerHigh
    val text = when (evidence) {
        is Evidence.Counts -> if (evidence.searches > 0) {
            stringResource(R.string.subagent_team_evidence_both, evidence.searches, evidence.read)
        } else {
            stringResource(R.string.subagent_team_evidence_read, evidence.read)
        }
        is Evidence.Unread -> stringResource(R.string.subagent_team_evidence_unread, evidence.searches)
        Evidence.NoSources -> stringResource(R.string.subagent_team_no_sources)
    }
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(fill)
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (warn) {
            Icon(HugeIcons.Alert02, contentDescription = null, modifier = Modifier.size(12.dp), tint = color)
            Spacer(Modifier.width(4.dp))
        }
        Text(text, style = MaterialTheme.typography.labelSmall, color = color, maxLines = 1)
    }
}

// ---- faces ----

/**
 * A member's face in a ring showing where it stands (orbit while it works, a breath while it
 * thinks, still with animations off); [state] null draws the face alone.
 */
@Composable
fun SubAgentFace(face: MemberFace, state: MemberState?, modifier: Modifier = Modifier, size: Dp = FACE_SIZE) {
    if (state == null) {
        FaceDisc(face = face, size = size, modifier = modifier)
        return
    }
    val presence = ringOf(state)
    AgentRing(ink = face.ink, modifier = modifier, presence = presence, size = size, ring = 2.dp, gap = 1.dp) {
        FaceDisc(face = face, size = size - 6.dp, presence = presence)
    }
}

/** The member's picture or its sculpture. Decorative. */
@Composable
private fun FaceDisc(face: MemberFace, size: Dp, modifier: Modifier = Modifier, presence: RingPresence = RingPresence.IDLE) {
    when (val source = teammateFaceSource(face.name, face.look, face.image, face.emoji)) {
        is TeammateFaceSource.Sculpture -> SculptureDisc(face.name, source, face.ink.kiln, presence, size, modifier)
        is TeammateFaceSource.Image -> TeammatePicture(face.name, source, face.ink, presence, size, modifier)
    }
}

/** The approval card's body: who will work on what, one row per member. */
@Composable
fun SubAgentApprovalBody(briefs: List<TeamBrief>, modifier: Modifier = Modifier) {
    if (briefs.isEmpty()) return
    val settings = LocalSettings.current
    val roster = settings.getCurrentAssistant().subAgents
    val dark = LocalDarkMode.current
    val fallbackName = stringResource(R.string.subagent_team_member_fallback)
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        briefs.forEach { brief ->
            val name = (brief.agent ?: brief.label)?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackName
            val face = remember(name, roster, settings.assistants, dark) { settings.crewFace(name, null, roster, dark) }
            Row(verticalAlignment = Alignment.Top) {
                SubAgentFace(face = face, state = null, size = 26.dp)
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    val label = brief.label?.takeIf { brief.agent != null && !it.equals(name, ignoreCase = true) }
                    Text(
                        text = if (label != null) "$name · $label" else name,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = face.ink.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = brief.task,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Text(
            text = stringResource(R.string.subagent_team_approval_detail),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private val FACE_SIZE = 34.dp

/** Where a lane's text starts: the face and the gap after it. */
private val LANE_TEXT_START = 14.dp + 34.dp + 10.dp
private val CHIP_MAX_WIDTH = 168.dp
private const val MAX_STACKED_FACES = 4
private const val MAX_PLAN_SEGMENTS = 8
private const val MAX_SHORT_ERROR = 160
private const val BREATH_MS = 1600
private const val BREATH_LOW = 0.025f
private const val BREATH_HIGH = 0.075f
private const val BREATH_STILL = 0.045f
private const val TAIL_FADE_TOP = 0.3f

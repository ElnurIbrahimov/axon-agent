package me.rerere.rikkahub.ui.components.room

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.Clock01
import me.rerere.hugeicons.stroke.Task01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.room.RoomComposerMode
import me.rerere.rikkahub.room.RoomTaskFlow
import me.rerere.rikkahub.room.TeamPhase
import me.rerere.rikkahub.room.TeamTaskState
import me.rerere.rikkahub.subagent.MemberLive
import me.rerere.rikkahub.ui.components.subagent.LiveDot
import me.rerere.rikkahub.ui.components.subagent.SubAgentRosterOps
import me.rerere.rikkahub.ui.components.subagent.teammateActivity
import me.rerere.rikkahub.ui.components.message.tools.humanToolName
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import kotlin.uuid.Uuid

/** Rooms: arms a power with this text in the composer ("Run as crew task"); null outside a room. */
val LocalRoomComposer = staticCompositionLocalOf<((RoomComposerMode, String) -> Unit)?> { null }

/**
 * The crew task above the composer, in a crew chat or a 1:1 chat with a lead: who leads, the plan
 * with each item's state and worker (and, while a crew helper works an item in the background,
 * what it is doing now), where it is, and the owner's two controls (carry on when it waits, end it).
 */
@Composable
fun TeamTaskCard(
    task: TeamTaskState,
    board: List<RoomTaskEntity>,
    roster: RoomRoster,
    /** Nothing is running in the chat: a task not waiting on the owner was cut off. */
    idle: Boolean,
    onEnd: () -> Unit,
    onCarryOn: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * Answers "Part of the task, or just chat?", asked while [TeamTaskState.chatOrTask] holds a
     * message of his that named nobody (true = part of the task). Null never asks.
     */
    onTaskOrChat: ((partOfTask: Boolean) -> Unit)? = null,
    /** The crew helpers' live runs by run id ([me.rerere.rikkahub.subagent.SubAgentLive.members]). */
    helpers: Map<String, MemberLive> = emptyMap(),
    /**
     * A 1:1 task whose crew is gone: his next message ends it with a notice, so the card says so
     * and offers End only (a Carry on would do nothing).
     */
    crewGone: Boolean = false,
) {
    var open by rememberSaveable(task.id) { mutableStateOf(true) }
    val lead = roster.peer(parse(task.lead))
    val rows = RoomTaskFlow.rows(task, board)
    val done = rows.count { it.status == RoomTaskEntity.Status.DONE.wire }
    val leadName = lead?.name.orEmpty()
    val waiting = !crewGone && (task.phase == TeamPhase.ASK_OWNER || idle)
    val status = if (crewGone) stringResource(R.string.room_team_crew_gone) else if (idle && task.phase != TeamPhase.ASK_OWNER) stringResource(R.string.room_team_paused) else when (task.phase) {
        TeamPhase.PLANNING -> stringResource(R.string.room_team_planning, leadName)
        TeamPhase.RUNNING -> stringResource(R.string.room_team_working, done, rows.size)
        TeamPhase.CHECK -> stringResource(R.string.room_team_checking, leadName)
        TeamPhase.REVIEW -> stringResource(R.string.room_team_reviewing)
        TeamPhase.FINAL -> stringResource(R.string.room_team_final, leadName)
        TeamPhase.ASK_OWNER -> task.question?.let { stringResource(R.string.room_team_waiting, it) }
            ?: stringResource(R.string.room_team_paused)
        TeamPhase.DONE, TeamPhase.CANCELLED -> ""
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Column(
            modifier = Modifier
                .animateContentSize()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Surface(onClick = { open = !open }, color = Color.Transparent, shape = RoundedCornerShape(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (lead != null) {
                        AgentFace(peer = lead, size = 22.dp)
                    } else {
                        Icon(HugeIcons.Task01, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = task.goal,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = status,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (waiting || crewGone) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (open) {
                rows.forEach { row -> ItemLine(row, task, roster, helpers) }
            }
            if (onTaskOrChat != null && task.chatOrTask != null) TaskOrChatChip(onAnswer = onTaskOrChat)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.room_team_title),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (waiting) {
                    AppQuietButton(onClick = onCarryOn, accent = true) { Text(stringResource(R.string.room_team_carry_on)) }
                }
                AppQuietButton(onClick = onEnd) { Text(stringResource(R.string.room_team_end)) }
            }
        }
    }
}

@Composable
private fun ItemLine(row: RoomTaskEntity, task: TeamTaskState, roster: RoomRoster, helpers: Map<String, MemberLive>) {
    val item = task.items[row.id]
    val worker = item?.assignee?.let { roster.peer(parse(it)) }
    // A crew helper working this item in the background: what it is doing now, on the item's line.
    val helper = (row.runId ?: item?.runId)?.let { helpers[it] }?.takeIf { SubAgentRosterOps.isLive(it) }
    val dropped = row.status == RoomTaskEntity.Status.DROPPED.wire
    val (icon, tint) = when (row.status) {
        RoomTaskEntity.Status.DONE.wire -> HugeIcons.CheckmarkCircle02 to MaterialTheme.colorScheme.primary
        RoomTaskEntity.Status.BLOCKED.wire -> HugeIcons.Alert02 to MaterialTheme.colorScheme.tertiary
        else -> HugeIcons.Clock01 to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(icon, contentDescription = row.status, tint = tint, modifier = Modifier.size(14.dp))
        Text(
            text = row.title,
            style = MaterialTheme.typography.bodySmall,
            textDecoration = if (dropped) TextDecoration.LineThrough else null,
            color = if (dropped) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (helper != null) {
            LiveDot()
            Text(
                text = teammateActivity(helper),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = HELPER_LABEL_MAX),
            )
        }
        if (worker != null) {
            Text(worker.name, style = MaterialTheme.typography.labelSmall, color = worker.ink.ink, maxLines = 1)
        }
    }
}

private val HELPER_LABEL_MAX = 120.dp

/** Under a team task's answer: each cited item and whether a tool result backs it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TeamProofRow(report: UIMessageAnnotation.TeamReport, modifier: Modifier = Modifier) {
    if (report.proofs.isEmpty()) return
    val backed = report.proofs.count { it.verdict == "verified" }
    Column(modifier = modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = stringResource(R.string.room_team_proof_summary, backed, report.proofs.size),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            report.proofs.forEach { proof ->
                val verified = proof.verdict == "verified"
                val label = when (proof.verdict) {
                    "verified" -> stringResource(R.string.room_team_proof_verified)
                    "not_done" -> stringResource(R.string.room_team_proof_not_done)
                    "unknown" -> stringResource(R.string.room_team_proof_unknown)
                    else -> stringResource(R.string.room_team_proof_unverified)
                }
                val tools = proof.tools.take(2).joinToString(", ") { humanToolName(it) }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (verified) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.tertiaryContainer,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Icon(
                            imageVector = if (verified) HugeIcons.CheckmarkCircle02 else HugeIcons.Alert02,
                            contentDescription = null,
                            modifier = Modifier.size(12.dp),
                        )
                        Text(
                            text = buildString {
                                append("#").append(proof.ref).append(' ').append(label)
                                proof.by?.let { append(" · ").append(it) }
                                if (verified && tools.isNotEmpty()) append(" · ").append(tools)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/**
 * "Part of the task, or just chat?": asked when a message that names nobody arrives while a team
 * task runs, so a passing remark is not taken as the owner's answer to the task.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TaskOrChatChip(onAnswer: (partOfTask: Boolean) -> Unit, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        modifier = modifier.fillMaxWidth(),
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
        ) {
            Text(
                text = stringResource(R.string.room_task_or_chat),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.padding(end = 4.dp),
            )
            AppQuietButton(onClick = { onAnswer(true) }, accent = true) { Text(stringResource(R.string.room_task_part)) }
            AppQuietButton(onClick = { onAnswer(false) }, contentColor = MaterialTheme.colorScheme.onTertiaryContainer) {
                Text(stringResource(R.string.room_task_just_chat))
            }
        }
    }
}

/** Under an agent's "TEAM TASK: …" line: arms Crew task with the goal in the composer. */
@Composable
fun TeamProposalButton(goal: String, modifier: Modifier = Modifier) {
    val arm = LocalRoomComposer.current ?: return
    AppQuietButton(onClick = { arm(RoomComposerMode.TeamTask, goal) }, accent = true, modifier = modifier) {
        Icon(HugeIcons.Task01, contentDescription = null, modifier = Modifier.size(14.dp))
        Text(stringResource(R.string.room_team_run_proposal), modifier = Modifier.padding(start = 6.dp))
    }
}

private fun parse(raw: String): Uuid? = try {
    Uuid.parse(raw)
} catch (notAnId: IllegalArgumentException) {
    null
}

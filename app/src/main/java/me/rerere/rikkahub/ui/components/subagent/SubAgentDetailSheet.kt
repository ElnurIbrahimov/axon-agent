package me.rerere.rikkahub.ui.components.subagent

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.Link01
import me.rerere.hugeicons.stroke.Message01
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.isCrewMember
import me.rerere.rikkahub.subagent.MemberLive
import me.rerere.rikkahub.subagent.SubAgentDefaults
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.subagent.SubAgentTemplates
import me.rerere.rikkahub.ui.components.message.tools.humanToolName
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.ui.components.ui.AppTextField
import me.rerere.rikkahub.ui.components.ui.rememberAppHaptics
import me.rerere.rikkahub.ui.theme.AgentInk
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.ui.theme.contentTitle
import kotlin.uuid.Uuid

/** Runs the desk lists (live first, then the ledger's). */
private const val RUNS_SHOWN = 8

/**
 * A teammate's desk: who it is (face, name, what it is good at, model, abilities, limits), what it
 * is doing and has done (live runs from [live], past ones from the run ledger by its id; tap one
 * to read its transcript), and what it learned from him. Ask directly puts `@Name ` in the
 * composer; Teach adds a one-line lesson to its instructions (the last ten are kept). Edit, turn
 * off, and remove (the drawer offers Undo).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SubAgentDetailSheet(
    owner: Assistant,
    profile: SubAgentProfile,
    ink: AgentInk,
    settings: Settings,
    live: StateFlow<Map<String, MemberLive>>,
    loadPastRuns: suspend () -> List<SubAgentPastRun>,
    onDismiss: () -> Unit,
    onAskDirectly: () -> Unit,
    onEdit: () -> Unit,
    onSetEnabled: (Boolean) -> Unit,
    onRemove: () -> Unit,
    onTeach: (String) -> Unit,
    onForgetLesson: (Int) -> Unit,
    onOpenRun: (Uuid) -> Unit,
) {
    val members by live.collectAsStateWithLifecycle()
    val haptics = rememberAppHaptics()
    val runsNow = remember(members, profile.id) { SubAgentRosterOps.liveRunsOf(members, profile.id) }
    // Read again when a run starts or ends here, so a finished one moves into the list.
    val pastRuns by produceState<List<SubAgentPastRun>?>(null, profile.id, runsNow.size) {
        value = loadPastRuns()
    }
    val ticking = runsNow.isNotEmpty()
    val now by produceState(System.currentTimeMillis(), ticking) {
        value = System.currentTimeMillis()
        while (ticking) {
            delay(1_000)
            value = System.currentTimeMillis()
        }
    }
    var teaching by remember { mutableStateOf(false) }
    var lesson by remember { mutableStateOf("") }
    val defaultName = stringResource(R.string.assistant_page_default_assistant)
    val ownerName = owner.name.ifBlank { defaultName }
    val member = profile.linkedAssistantId?.let { id -> settings.assistants.firstOrNull { it.id == id } }
    // Linked to one of his own assistants (from before the crew); a crew member is just its seat.
    val linked = member?.takeIf { !it.isCrewMember() }

    AppBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Who it is.
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                TeammateFace(
                    name = profile.name,
                    avatar = profile.avatar,
                    ink = ink,
                    size = 56.dp,
                    presence = teammateRingPresence(runsNow.firstOrNull()?.state),
                    dimmed = !profile.enabled,
                    look = profile.look,
                    image = profile.image,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = profile.name,
                        style = MaterialTheme.typography.contentTitle,
                        color = if (profile.enabled) ink.ink else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (linked != null) {
                            Icon(HugeIcons.Link01, contentDescription = null, modifier = Modifier.size(12.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        val whose = if (linked != null) {
                            stringResource(R.string.subagent_roster_linked_to, linked.name.ifBlank { defaultName })
                        } else {
                            stringResource(R.string.subagent_roster_team_of, ownerName)
                        }
                        val off = if (profile.enabled) "" else " · " + stringResource(R.string.subagent_roster_off)
                        Text(
                            text = whose + off,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (profile.description.isNotBlank()) {
                Text(text = profile.description, style = MaterialTheme.typography.bodyLarge)
            }

            // Model, abilities, how it is called, limits.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val modelName = settings.findModelById(profile.modelId ?: member?.takeIf { it.isCrewMember() }?.chatModelId)?.let { me.rerere.rikkahub.ui.components.message.tools.prettyModelName(it.displayName, it.modelId) }?.takeIf { it.isNotBlank() }
                // With no model of its own: a crew member runs on the app's default chat model, a seat
                // linked to his own assistant on that one's, an unlinked one on the lead's.
                Pill(
                    text = modelName ?: if (member?.isCrewMember() == true) {
                        stringResource(R.string.subagent_roster_model_app_default)
                    } else {
                        stringResource(R.string.subagent_roster_model_same, linked?.name?.ifBlank { defaultName } ?: ownerName)
                    },
                    strong = true,
                )
                abilityChips(profile).forEach { Pill(text = it) }
                if (!profile.autoDelegate) Pill(text = stringResource(R.string.subagent_roster_delegation_mention))
                when (profile.memory) {
                    SubAgentTemplates.MEMORY_SHARED -> Pill(text = stringResource(R.string.subagent_roster_memory_shared, ownerName))
                    SubAgentTemplates.MEMORY_OWN -> Pill(text = stringResource(R.string.subagent_roster_memory_own))
                }
            }
            Text(
                text = limitsLine(profile),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppPrimaryButton(onClick = onAskDirectly, enabled = profile.enabled) {
                    Icon(HugeIcons.Message01, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(6.dp))
                    Text(stringResource(R.string.subagent_roster_ask_directly))
                }
                AppSecondaryButton(onClick = { teaching = !teaching }) {
                    Icon(HugeIcons.Idea01, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(6.dp))
                    Text(stringResource(R.string.subagent_roster_teach))
                }
            }

            // Teach, and what it learned.
            if (teaching) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppTextField(
                        value = lesson,
                        onValueChange = { lesson = it.replace('\n', ' ').take(SubAgentRosterOps.LESSON_MAX_CHARS) },
                        placeholder = { Text(stringResource(R.string.subagent_roster_teach_placeholder)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    AppQuietButton(
                        onClick = {
                            haptics.confirm()
                            onTeach(lesson)
                            lesson = ""
                        },
                        enabled = lesson.isNotBlank(),
                        accent = true,
                    ) { Text(stringResource(R.string.subagent_roster_teach_add)) }
                }
            }
            if (profile.lessons.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SectionTitle(stringResource(R.string.subagent_roster_lessons))
                    profile.lessons.forEachIndexed { index, text ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .padding(end = 10.dp)
                                    .size(5.dp)
                                    .background(ink.ink, CircleShape),
                            )
                            Text(text = text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                            IconButton(onClick = { onForgetLesson(index) }) {
                                Icon(
                                    HugeIcons.Cancel01,
                                    contentDescription = stringResource(R.string.subagent_roster_lesson_forget, text),
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    Text(
                        text = stringResource(R.string.subagent_roster_lessons_cap),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // What it is doing and has done.
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SectionTitle(stringResource(R.string.subagent_roster_runs))
                runsNow.forEach { run ->
                    LiveRunRow(run = run, nowMs = now, onOpen = run.childConversationId?.toUuidOrNull()?.let { id -> { onOpenRun(id) } })
                }
                val liveIds = runsNow.map { it.runId }.toSet()
                val past = pastRuns.orEmpty().filter { it.runId !in liveIds }.take((RUNS_SHOWN - runsNow.size).coerceAtLeast(0))
                past.forEach { run ->
                    PastRunRow(run = run, onOpen = run.childConversationId?.toUuidOrNull()?.let { id -> { onOpenRun(id) } })
                }
                if (runsNow.isEmpty() && past.isEmpty() && pastRuns != null) {
                    Text(
                        text = stringResource(R.string.subagent_roster_runs_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                AppQuietButton(onClick = onEdit) {
                    Icon(HugeIcons.PencilEdit01, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(6.dp))
                    Text(stringResource(R.string.subagent_roster_edit))
                }
                AppQuietButton(onClick = {
                    haptics.toggle(!profile.enabled)
                    onSetEnabled(!profile.enabled)
                }) {
                    Text(
                        if (profile.enabled) stringResource(R.string.subagent_roster_turn_off) else stringResource(R.string.subagent_roster_turn_on),
                    )
                }
                Spacer(Modifier.weight(1f))
                AppQuietButton(onClick = onRemove, contentColor = MaterialTheme.colorScheme.error) {
                    Icon(HugeIcons.Delete01, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(6.dp))
                    Text(stringResource(R.string.subagent_roster_remove))
                }
            }
        }
    }
}

/** The abilities as words: the presets it has, then any custom tool by its name. */
@Composable
private fun abilityChips(profile: SubAgentProfile): List<String> {
    val tools = profile.tools ?: return listOf(stringResource(R.string.subagent_roster_abilities_default_short))
    val presets = SubAgentTemplates.abilitiesOf(tools)
    val covered = presets.flatMap { it.tools }.toSet()
    return presets.sortedBy { it.ordinal }.map { abilityLabel(it) } +
        tools.filter { it !in covered }.map { humanToolName(it) }
}

/** "Each run: 12 steps · 5 min · 60k tokens". */
@Composable
internal fun limitsLine(profile: SubAgentProfile): String {
    val steps = profile.maxTrips ?: SubAgentDefaults.DEFAULT_MAX_TRIPS
    val minutes = ((profile.timeoutSeconds ?: SubAgentDefaults.DEFAULT_TIMEOUT_SECONDS) + 59) / 60
    val parts = listOf(
        pluralStringResource(R.plurals.subagent_roster_steps, steps, steps),
        pluralStringResource(R.plurals.subagent_roster_minutes, minutes, minutes),
        profile.maxTokensPerRun?.let { cap ->
            pluralStringResource(R.plurals.subagent_roster_tokens, cap, SubAgentRosterOps.compactTokens(cap.toLong()))
        } ?: stringResource(R.string.subagent_roster_limit_no_token_cap),
    )
    return stringResource(R.string.subagent_roster_limits_line, parts.joinToString(" · "))
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .padding(bottom = 4.dp)
            .semantics { heading() },
    )
}

/** A quiet pill; [strong] is the model, in the text colour. */
@Composable
private fun Pill(text: String, strong: Boolean = false) {
    Surface(shape = CircleShape, color = MaterialTheme.appSurfaces.raised) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (strong) FontWeight.SemiBold else FontWeight.Normal,
            color = if (strong) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

/** A run going now: the live dot, what it is doing, for how long. */
@Composable
private fun LiveRunRow(run: MemberLive, nowMs: Long, onOpen: (() -> Unit)?) {
    val seconds = ((nowMs - run.startedAtMs) / 1000L).coerceAtLeast(0L)
    RunRow(
        onOpen = onOpen,
        live = true,
        markColor = MaterialTheme.colorScheme.primary,
        title = teammateActivity(run),
        detail = buildList {
            add(elapsed(seconds))
            if (run.tokens > 0) add(pluralStringResource(R.plurals.subagent_roster_tokens, run.tokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), SubAgentRosterOps.compactTokens(run.tokens)))
        }.joinToString(" · "),
    )
}

/** A finished (or interrupted) run from the ledger: its outcome, its brief, when, what it cost. */
@Composable
private fun PastRunRow(run: SubAgentPastRun, onOpen: (() -> Unit)?) {
    val outcome = runOutcome(run.status)
    val now = System.currentTimeMillis()
    val whenText = DateUtils.getRelativeTimeSpanString(run.finishedAtMs ?: run.startedAtMs, now, DateUtils.MINUTE_IN_MILLIS).toString()
    RunRow(
        onOpen = onOpen,
        live = false,
        markColor = outcome.second,
        title = run.label.ifBlank { outcome.first },
        detail = buildList {
            add(outcome.first)
            add(whenText)
            run.tokens?.takeIf { it > 0 }?.let { tokens ->
                add(pluralStringResource(R.plurals.subagent_roster_tokens, tokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), SubAgentRosterOps.compactTokens(tokens)))
            }
        }.joinToString(" · "),
    )
}

/** One run: its mark (the live dot, or its outcome's colour), a title and a detail line; a tap opens it when it can. */
@Composable
private fun RunRow(onOpen: (() -> Unit)?, live: Boolean, markColor: Color, title: String, detail: String) {
    val body: @Composable () -> Unit = {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(horizontal = 4.dp, vertical = 6.dp),
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(16.dp)) {
                if (live) {
                    LiveDot()
                } else {
                    Box(modifier = Modifier.size(7.dp).background(markColor, CircleShape))
                }
            }
            Spacer(Modifier.size(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onOpen != null) {
                Icon(HugeIcons.ArrowRight01, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (onOpen != null) {
        Surface(onClick = onOpen, color = Color.Transparent, shape = MaterialTheme.shapes.small) { body() }
    } else {
        body()
    }
}

/** A ledger status in his words, and its mark colour. */
@Composable
private fun runOutcome(status: String): Pair<String, Color> = when (status) {
    "succeeded" -> stringResource(R.string.subagent_roster_run_done) to MaterialTheme.appSurfaces.success
    "failed" -> stringResource(R.string.subagent_roster_run_failed) to MaterialTheme.colorScheme.error
    "timed_out" -> stringResource(R.string.subagent_roster_run_timed_out) to MaterialTheme.colorScheme.error
    "cancelled" -> stringResource(R.string.subagent_roster_run_stopped) to MaterialTheme.colorScheme.onSurfaceVariant
    "process_lost" -> stringResource(R.string.subagent_roster_run_lost) to MaterialTheme.appSurfaces.warning
    "queued", "awaiting_approval" -> stringResource(R.string.subagent_roster_state_queued) to MaterialTheme.colorScheme.onSurfaceVariant
    else -> stringResource(R.string.subagent_roster_run_working) to MaterialTheme.colorScheme.primary
}

/** "7s", "1m 05s" (the room's own format). */
@Composable
private fun elapsed(seconds: Long): String =
    if (seconds < 60) {
        stringResource(R.string.room_live_seconds, seconds.toString())
    } else {
        stringResource(R.string.room_live_minutes, (seconds / 60).toString(), (seconds % 60).toString().padStart(2, '0'))
    }

private fun String.toUuidOrNull(): Uuid? = try {
    Uuid.parse(this)
} catch (notAnId: IllegalArgumentException) {
    null
}

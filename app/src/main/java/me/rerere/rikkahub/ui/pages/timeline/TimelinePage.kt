package me.rerere.rikkahub.ui.pages.timeline

import androidx.compose.material3.LoadingIndicator
import me.rerere.hugeicons.stroke.History
import me.rerere.rikkahub.ui.components.ui.EmptyState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import me.rerere.rikkahub.ui.components.ui.AppFilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Analytics01
import me.rerere.hugeicons.stroke.Brain02
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.Message01
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.Time02
import me.rerere.hugeicons.stroke.WebDesign01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.timeline.TimelineEvent
import me.rerere.rikkahub.data.timeline.matchesTimelineQuery
import me.rerere.rikkahub.data.timeline.parseTimelineRange
import me.rerere.rikkahub.data.timeline.TimelineKind
import me.rerere.rikkahub.data.timeline.TimelineTarget
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.utils.UiState
import me.rerere.rikkahub.utils.only
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel

/** The Timeline tab's monthly recap entry (D-9 program Phase 9) and its sheet. */
@Composable
internal fun TimelineRecapAction() {
    val recapVm: RecapVM = koinViewModel()
    var showRecap by remember { mutableStateOf(false) }
    if (showRecap) {
        RecapSheet(vm = recapVm, onDismiss = { showRecap = false })
    }
    IconButton(onClick = { showRecap = true }) {
        Icon(
            imageVector = HugeIcons.Analytics01,
            contentDescription = stringResource(R.string.recap_entry),
        )
    }
}

/**
 * SOTA plan 1.2 - the Life Timeline: one reverse-chronological stream over chats,
 * memories, artifacts, research, runs and scheduled jobs. Read-only;
 * every row deep-links to its home surface.
 */
@Composable
internal fun TimelineBody(padding: PaddingValues, vm: TimelineVM = koinViewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val filter by vm.filter.collectAsStateWithLifecycle()
    val rawQuery by vm.query.collectAsStateWithLifecycle()
    val semanticHits by vm.semanticHits.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    val settings = LocalSettings.current

    // The column takes only the top of the padding: the chips scroll edge to edge and the
    // list keeps the sides and the bottom inside, so its last rows clear the nav bar.
    val sides = padding.only(start = true, end = true)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding.only(top = true)),
    ) {
        TimelineSearchField(value = rawQuery, onValueChange = { vm.query.value = it }, sides = sides)
        TimelineFilterRow(selected = filter, onSelect = { vm.filter.value = it }, sides = sides)
        // SOTA 1.3 - a parsed natural time phrase narrows the stream; tap the chip to clear.
        val parsedRange = remember(rawQuery) { parseTimelineRange(rawQuery) }
        if (parsedRange != null) {
            Row(
                modifier = Modifier
                    .padding(sides)
                    .padding(vertical = 4.dp),
            ) {
                AppFilterChip(
                    selected = true,
                    onClick = { vm.query.value = "" },
                    label = { Text(parsedRange.label()) },
                )
            }
        }
        when (val current = state) {
            UiState.Idle, UiState.Loading -> {
                // The centred states keep the bottom inset, so they centre above the nav bar.
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(padding.only(bottom = true)),
                    contentAlignment = Alignment.Center,
                ) {
                    LoadingIndicator()
                }
            }
            is UiState.Error -> {
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(padding.only(bottom = true)),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            stringResource(
                                R.string.timeline_load_failed,
                                current.error.message ?: current.error::class.simpleName.orEmpty(),
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        AppQuietButton(onClick = { vm.load() }) {
                            Text(stringResource(R.string.confirm))
                        }
                    }
                }
            }
            is UiState.Success -> {
                // SOTA 1.4 - the semantic arm's hits merge into the base stream.
                val merged = remember(current.data, semanticHits) {
                    (current.data + semanticHits)
                        .distinctBy { it.id }
                        .sortedByDescending { it.timestampMs }
                }
                TimelineList(
                    events = merged
                        .filter { filter == null || it.kind == filter }
                        .filter { matchesTimelineQuery(it, rawQuery, parsedRange) },
                    onOpen = { event ->
                        openTarget(navController, settings.getCurrentAssistant().id.toString(), event)
                    },
                    contentPadding = padding.only(start = true, end = true, bottom = true) +
                        PaddingValues(vertical = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun TimelineSearchField(value: String, onValueChange: (String) -> Unit, sides: PaddingValues) {
    AppTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier
            .fillMaxWidth()
            .padding(sides)
            .padding(vertical = 4.dp),
        singleLine = true,
        placeholder = { Text(stringResource(R.string.timeline_search_hint)) },
    )
}

@Composable
private fun TimelineFilterRow(selected: TimelineKind?, onSelect: (TimelineKind?) -> Unit, sides: PaddingValues) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(sides),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AppFilterChip(
            selected = selected == null,
            onClick = { onSelect(null) },
            label = { Text(stringResource(R.string.timeline_filter_all)) },
        )
        TimelineKind.entries.forEach { kind ->
            AppFilterChip(
                selected = selected == kind,
                onClick = { onSelect(if (selected == kind) null else kind) },
                label = { Text(kindLabel(kind)) },
            )
        }
    }
}

@Composable
private fun TimelineList(
    events: List<TimelineEvent>,
    onOpen: (TimelineEvent) -> Unit,
    contentPadding: PaddingValues,
) {
    if (events.isEmpty()) {
        EmptyState(
            icon = HugeIcons.History,
            text = stringResource(R.string.timeline_empty),
            modifier = Modifier.padding(contentPadding),
        )
        return
    }
    val zone = ZoneId.systemDefault()
    val grouped = remember(events) {
        events
            .groupBy { Instant.ofEpochMilli(it.timestampMs).atZone(zone).toLocalDate() }
            .entries
            .sortedByDescending { it.key }
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        grouped.forEach { (date, dayEvents) ->
            item(key = "header-$date") {
                Text(
                    text = dayLabel(date),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, start = 4.dp),
                )
            }
            items(dayEvents, key = { it.id }) { event ->
                TimelineRow(event = event, onClick = { onOpen(event) })
            }
        }
    }
}

@Composable
private fun dayLabel(date: LocalDate): String {
    val today = LocalDate.now()
    return when (date) {
        today -> stringResource(R.string.timeline_today)
        today.minusDays(1) -> stringResource(R.string.timeline_yesterday)
        else -> date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
    }
}

@Composable
internal fun TimelineRow(event: TimelineEvent, onClick: () -> Unit) {
    AppCard(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = kindIcon(event.kind),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = event.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
                if (event.snippet.isNotBlank()) {
                    Text(
                        text = event.snippet,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
            Text(
                text = remember(event.timestampMs) {
                    Instant.ofEpochMilli(event.timestampMs).atZone(ZoneId.systemDefault())
                        .format(DateTimeFormatter.ofPattern("HH:mm"))
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun kindLabel(kind: TimelineKind): String = stringResource(
    when (kind) {
        TimelineKind.CHAT -> R.string.timeline_kind_chat
        TimelineKind.MEMORY -> R.string.timeline_kind_memory
        TimelineKind.ARTIFACT -> R.string.timeline_kind_artifact
        TimelineKind.RESEARCH -> R.string.timeline_kind_research
        TimelineKind.RUN -> R.string.timeline_kind_run
        TimelineKind.JOB -> R.string.timeline_kind_job
    }
)

private fun kindIcon(kind: TimelineKind): ImageVector = when (kind) {
    TimelineKind.CHAT -> HugeIcons.Message01
    TimelineKind.MEMORY -> HugeIcons.Brain02
    TimelineKind.ARTIFACT -> HugeIcons.WebDesign01
    TimelineKind.RESEARCH -> HugeIcons.GlobalSearch
    TimelineKind.RUN -> HugeIcons.Play
    TimelineKind.JOB -> HugeIcons.Time02
}

internal fun openTarget(navigator: Navigator, assistantId: String, event: TimelineEvent) {
    when (val target = event.target) {
        is TimelineTarget.Chat -> navigator.navigate(Screen.Chat(target.conversationId))
        TimelineTarget.Memory -> navigator.navigate(Screen.AssistantMemory(assistantId))
        TimelineTarget.Artifacts -> navigator.navigate(Screen.Artifacts)
        TimelineTarget.Research -> navigator.navigate(Screen.SettingResearch)
        TimelineTarget.AgentRuns -> navigator.navigate(Screen.SettingAgentActivity)
        TimelineTarget.ScheduledJobs -> navigator.navigate(Screen.SettingScheduledJobs)
    }
}

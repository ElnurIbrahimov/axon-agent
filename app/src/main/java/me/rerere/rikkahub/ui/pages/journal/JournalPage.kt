package me.rerere.rikkahub.ui.pages.journal

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.LocalDate
import kotlin.math.roundToInt
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.theme.AppSpacing
import me.rerere.rikkahub.data.ai.memory.DayEpisode
import me.rerere.rikkahub.data.ai.memory.JournalEntry
import me.rerere.rikkahub.data.ai.memory.TRACK_RECORD_ALL
import me.rerere.rikkahub.data.ai.memory.TrackRecord
import me.rerere.rikkahub.data.ai.memory.dueJournalEntries
import me.rerere.rikkahub.data.ai.memory.trackRecord
import me.rerere.rikkahub.ui.components.ui.AppBarRow
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppDropdownMenu
import me.rerere.rikkahub.ui.components.ui.AppMenuItem
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.ui.components.ui.AppSectionHeader
import me.rerere.rikkahub.ui.components.ui.SkeletonList
import me.rerere.rikkahub.ui.components.ui.appItemMotion
import me.rerere.rikkahub.ui.components.ui.humanDay
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel

private fun dateLabel(iso: String): String = humanDay(iso)

private fun dateLabel(ms: Long): String = humanDay(ms)

private fun pct(value: Double) = (value * 100).roundToInt()

/**
 * Phase 4 - the decision journal: calls ready to check, the track record, calls still
 * waiting, the nightly day pages, and the personal recall check.
 */
@Composable
fun JournalPage(vm: JournalVM = koinViewModel()) {
    val entries by vm.entries.collectAsStateWithLifecycle()
    val episodes by vm.episodes.collectAsStateWithLifecycle()
    val learn by vm.learnEnabled.collectAsStateWithLifecycle()
    val today = LocalDate.now()
    val loaded = entries != null
    val all = entries.orEmpty()
    val due = dueJournalEntries(all, today)
    val dueIds = due.map { it.id }.toSet()
    val waiting = all.filter { it.outcome == null && it.id !in dueIds }.sortedBy { it.checkBy }
    val checked = all.filter { it.outcome != null }.sortedByDescending { it.resolvedAtMs ?: 0L }.take(20)
    val records = trackRecord(all)

    AppPage(title = stringResource(R.string.journal_title)) { innerPadding ->
        // A skeleton until the journal is read: the "no calls" hints used to flash on open.
        if (!loaded) {
            SkeletonList(modifier = Modifier.fillMaxSize().padding(innerPadding))
        } else LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (due.isNotEmpty()) {
                item(key = "h-due") { AppSectionHeader(stringResource(R.string.journal_section_due), modifier = appItemMotion()) }
                items(due, key = { "due-" + it.id }) { entry -> DueCard(entry, vm, modifier = appItemMotion()) }
            }
            item(key = "h-record") { AppSectionHeader(stringResource(R.string.journal_section_record), modifier = appItemMotion()) }
            item(key = "record") { TrackRecordCard(records, modifier = appItemMotion()) }
            if (waiting.isNotEmpty()) {
                item(key = "h-waiting") { AppSectionHeader(stringResource(R.string.journal_section_waiting), modifier = appItemMotion()) }
                items(waiting, key = { "w-" + it.id }) { entry -> EntryRow(entry, vm, modifier = appItemMotion()) }
            } else if (due.isEmpty() && checked.isEmpty()) {
                item(key = "calls-empty") { Hint(stringResource(R.string.journal_empty_calls), modifier = appItemMotion()) }
            }
            if (checked.isNotEmpty()) {
                item(key = "h-checked") { AppSectionHeader(stringResource(R.string.journal_section_checked), modifier = appItemMotion()) }
                items(checked, key = { "c-" + it.id }) { entry -> EntryRow(entry, vm, modifier = appItemMotion()) }
            }
            item(key = "h-days") { AppSectionHeader(stringResource(R.string.journal_section_days), modifier = appItemMotion()) }
            item(key = "write-now") {
                var started by remember { mutableStateOf(false) }
                var tapped by remember { mutableStateOf(false) }
                val result by vm.writeResult.collectAsStateWithLifecycle()
                // A finished run frees the button and says what came of it.
                androidx.compose.runtime.LaunchedEffect(result) { if (result != null) started = false }
                AppSecondaryButton(
                    enabled = !started,
                    onClick = {
                        started = true
                        tapped = true
                        vm.writeYesterdayNow()
                    },
                ) {
                    Text(stringResource(if (started) R.string.journal_writing else R.string.journal_write_yesterday))
                }
                result?.takeIf { tapped && !started }?.let {
                    Text(
                        stringResource(
                            when (it) {
                                me.rerere.rikkahub.service.DreamResult.WRITTEN -> R.string.journal_write_written
                                me.rerere.rikkahub.service.DreamResult.ALREADY -> R.string.journal_write_already
                                me.rerere.rikkahub.service.DreamResult.EMPTY -> R.string.journal_write_empty
                                me.rerere.rikkahub.service.DreamResult.NO_MODEL -> R.string.journal_write_no_model
                                me.rerere.rikkahub.service.DreamResult.FAILED -> R.string.journal_write_failed
                            },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (it == me.rerere.rikkahub.service.DreamResult.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            val days = episodes.orEmpty().take(14)
            if (days.isEmpty()) {
                item(key = "days-empty") { Hint(stringResource(R.string.journal_days_empty), modifier = appItemMotion()) }
            } else {
                items(days, key = { "d-" + it.date }) { episode -> DayCard(episode, modifier = appItemMotion()) }
            }
            item(key = "h-recall") { AppSectionHeader(stringResource(R.string.journal_section_recall), modifier = appItemMotion()) }
            item(key = "recall") { RecallCard(vm, modifier = appItemMotion()) }
            // The setting comes last: the page opens on the calls, not on a switch.
            item(key = "learn") {
                AppCardGroup(modifier = appItemMotion()) {
                    row(
                        title = R.string.journal_learn_title,
                        subtitle = R.string.journal_learn_desc,
                        checked = learn,
                        onCheckedChange = vm::setLearnEnabled,
                    )
                }
            }
        }
    }
}

@Composable
private fun Hint(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(horizontal = AppSpacing.l),
    )
}

@Composable
private fun entryMeta(entry: JournalEntry): String {
    val parts = mutableListOf(
        stringResource(if (entry.type == "decision") R.string.journal_type_decision else R.string.journal_type_prediction),
        entry.category,
        dateLabel(entry.madeAtMs),
    )
    entry.confidence?.let { parts += stringResource(R.string.journal_confidence, pct(it)) }
    return parts.joinToString(" · ")
}

@Composable
private fun DueCard(entry: JournalEntry, vm: JournalVM, modifier: Modifier = Modifier) {
    AppCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(entry.statement, style = MaterialTheme.typography.titleLarge)
            Text(entryMeta(entry), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                AppQuietButton(onClick = { vm.postpone(entry.id) }) {
                    Text(stringResource(R.string.journal_not_sure))
                }
                AppQuietButton(onClick = { vm.setOutcome(entry.id, "partly") }) {
                    Text(stringResource(R.string.journal_outcome_partly))
                }
                AppSecondaryButton(onClick = { vm.setOutcome(entry.id, "wrong") }) {
                    Text(stringResource(R.string.journal_outcome_wrong))
                }
                AppPrimaryButton(onClick = { vm.setOutcome(entry.id, "right") }) {
                    Text(stringResource(R.string.journal_outcome_right))
                }
            }
        }
    }
}

@Composable
private fun TrackRecordCard(records: List<TrackRecord>, modifier: Modifier = Modifier) {
    AppCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        if (records.isEmpty()) {
            Text(
                stringResource(R.string.journal_record_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                records.forEach { record ->
                    val name = if (record.category == TRACK_RECORD_ALL) stringResource(R.string.journal_record_all) else record.category
                    val caption = buildString {
                        append(stringResource(R.string.journal_record_row, pct(record.score), record.resolved))
                        record.avgConfidence?.let { append(" · ").append(stringResource(R.string.journal_confidence, pct(it))) }
                    }
                    AppBarRow(
                        label = name,
                        fraction = record.score.toFloat(),
                        value = stringResource(R.string.knows_percent, pct(record.score)),
                        caption = caption,
                    )
                }
            }
        }
    }
}

@Composable
private fun EntryRow(entry: JournalEntry, vm: JournalVM, modifier: Modifier = Modifier) {
    var menu by remember { mutableStateOf(false) }
    // A tap on Delete in the menu used to remove the call at once, with no way back.
    var confirmDelete by remember { mutableStateOf(false) }
    me.rerere.rikkahub.ui.components.ui.AppConfirmDialog(
        show = confirmDelete,
        title = stringResource(R.string.journal_delete_title),
        confirmText = stringResource(R.string.delete),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            confirmDelete = false
            vm.delete(entry.id)
        },
        onDismiss = { confirmDelete = false },
        destructive = true,
    ) { Text(stringResource(R.string.journal_delete_text)) }
    AppCard(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(entry.statement, style = MaterialTheme.typography.bodyLarge)
                val status = when (entry.outcome) {
                    "right" -> stringResource(R.string.journal_outcome_right)
                    "partly" -> stringResource(R.string.journal_outcome_partly)
                    "wrong" -> stringResource(R.string.journal_outcome_wrong)
                    else -> stringResource(R.string.journal_check_on, dateLabel(entry.checkBy))
                }
                Text(
                    entryMeta(entry) + " · " + status,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Box {
                IconButton(onClick = { menu = true }) {
                    Icon(HugeIcons.MoreVertical, contentDescription = stringResource(R.string.accessibility_more_options))
                }
                AppDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (entry.outcome != null) {
                        AppMenuItem(
                            text = { Text(stringResource(R.string.journal_reopen)) },
                            onClick = {
                                menu = false
                                vm.setOutcome(entry.id, null)
                            },
                        )
                    }
                    AppMenuItem(
                        destructive = true,
                        text = { Text(stringResource(R.string.delete)) },
                        onClick = {
                            menu = false
                            confirmDelete = true
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun DayCard(episode: DayEpisode, modifier: Modifier = Modifier) {
    AppCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(dateLabel(episode.date), style = MaterialTheme.typography.titleMedium)
            Text(episode.summary, style = MaterialTheme.typography.bodyLarge)
            val small = MaterialTheme.typography.bodySmall
            val muted = MaterialTheme.colorScheme.onSurfaceVariant
            if (episode.decisions.isNotEmpty()) {
                Text(stringResource(R.string.journal_decided, episode.decisions.joinToString("; ")), style = small, color = muted)
            }
            if (episode.openLoops.isNotEmpty()) {
                Text(stringResource(R.string.journal_still_open, episode.openLoops.joinToString("; ")), style = small, color = muted)
            }
            if (episode.recurring.isNotEmpty()) {
                Text(stringResource(R.string.journal_recurring, episode.recurring.joinToString("; ")), style = small, color = muted)
            }
        }
    }
}

@Composable
private fun RecallCard(vm: JournalVM, modifier: Modifier = Modifier) {
    val state by vm.recall.collectAsStateWithLifecycle()
    val running by vm.recallRunning.collectAsStateWithLifecycle()
    val recallError by vm.recallError.collectAsStateWithLifecycle()
    AppCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(R.string.journal_recall_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val runs = state?.runs.orEmpty()
            val last = runs.lastOrNull()
            if (last == null) {
                Text(stringResource(R.string.journal_recall_never), style = MaterialTheme.typography.bodyMedium)
            } else {
                val share = if (last.total == 0) 0 else last.found * 100 / last.total
                val line = buildString {
                    append(stringResource(R.string.journal_recall_result, last.found, last.total, share))
                    append(" · ").append(dateLabel(last.atMs))
                    me.rerere.rikkahub.data.ai.memory.previousComparableRun(runs)?.let { before ->
                        val previous = if (before.total == 0) 0 else before.found * 100 / before.total
                        append(" · ").append(stringResource(R.string.journal_recall_previous, previous))
                    }
                }
                Text(line, style = MaterialTheme.typography.titleSmall)
            }
            recallError?.let { reason ->
                Text(
                    stringResource(R.string.journal_recall_failed, reason),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            AppQuietButton(onClick = vm::runRecallCheck, enabled = !running, accent = true) {
                Text(stringResource(if (running) R.string.journal_recall_running else R.string.journal_recall_run))
            }
        }
    }
}

package me.rerere.rikkahub.ui.pages.research

import me.rerere.rikkahub.ui.components.ui.SkeletonList
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import me.rerere.rikkahub.utils.base64Encode
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.hugeicons.stroke.Message01
import me.rerere.hugeicons.stroke.Edit02
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Delete02
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.hugeicons.stroke.Share01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.research.ResearchSource
import me.rerere.rikkahub.data.ai.research.portableReport
import me.rerere.rikkahub.data.db.dao.ResearchRunDao
import me.rerere.rikkahub.data.db.entity.ResearchRunEntity
import me.rerere.rikkahub.ui.components.message.CitationSheet
import me.rerere.rikkahub.ui.components.message.CitationSource
import me.rerere.rikkahub.ui.components.message.toCitationSource
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppDangerButton
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.EmptyState
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.workflow.ui.rememberTickingNowMs
import org.koin.compose.koinInject
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton

/**
 * Research round - persisted deep-research reports: the history list (status, age, source
 * count, live stage for running rows), a report sheet with share/copy/delete, and a manual
 * "clear finished" action. Retention is also enforced opportunistically when new runs start.
 */
/** The research list's "clear finished" button and its confirmation. */
@Composable
internal fun ResearchClearAction() {
    val dao: ResearchRunDao = koinInject()
    val scope = rememberCoroutineScope()
    var confirmClear by remember { mutableStateOf(false) }
    AppConfirmDialog(
        show = confirmClear,
        title = stringResource(R.string.research_history_clear),
        confirmText = stringResource(R.string.delete),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            scope.launch { dao.deleteFinishedBefore(System.currentTimeMillis()) }
            confirmClear = false
        },
        onDismiss = { confirmClear = false },
        destructive = true,
        text = { Text(stringResource(R.string.research_history_clear_body)) },
    )
    IconButton(onClick = { confirmClear = true }) {
        Icon(HugeIcons.Delete02, contentDescription = stringResource(R.string.research_history_clear))
    }
}

/** The research runs: status, age and sources per row, and the report sheet. */
@Composable
internal fun ResearchHistoryList(padding: PaddingValues) {
    val dao: ResearchRunDao = koinInject()
    val checkpoints: me.rerere.rikkahub.data.ai.research.ResearchCheckpointStore = koinInject()
    val context = LocalContext.current
    // Null seed: an empty seed is indistinguishable from a
    // store with nothing in it, so the page flashed "No research yet" before the first
    // Room emission (Favorites/History/Entities already gate on null).
    val runs by remember { dao.observeRecent(100) }.collectAsStateWithLifecycle(initialValue = null)
    // The app's scope: leaving the page right after a delete must not cut it off before the row goes.
    val scope: me.rerere.rikkahub.AppScope = koinInject()
    // A deleted row's run stops, and its notes and checkpoint go with it.
    fun delete(runId: String) = scope.launch { me.rerere.rikkahub.service.ResearchWork.delete(context, dao, checkpoints, runId) }
    // L7 - a remembered wall-clock froze the relative ages at first composition.
    val nowMs by rememberTickingNowMs()
    var openRunId by remember { mutableStateOf<String?>(null) }
    val openRun = openRunId?.let { id -> runs.orEmpty().firstOrNull { it.id == id } }

    if (runs == null) {
        SkeletonList(modifier = Modifier.padding(padding))
    } else if (runs!!.isEmpty()) {
        EmptyState(
            icon = HugeIcons.GlobalSearch,
            text = stringResource(R.string.research_history_empty),
            modifier = Modifier.padding(padding),
        )
    } else {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(runs.orEmpty(), key = { it.id }) { run ->
                ResearchRow(
                    run = run,
                    nowMs = nowMs,
                    onOpen = { openRunId = run.id },
                    onDelete = { delete(run.id) },
                )
            }
        }
    }

    openRun?.let { run ->
        ResearchReportSheet(
            run = run,
            nowMs = nowMs,
            onDismiss = { openRunId = null },
            onDelete = {
                delete(run.id)
                openRunId = null
            },
        )
    }
}

@Composable
private fun ResearchRow(
    run: ResearchRunEntity,
    nowMs: Long,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
) {
    // Decoded once per row change: the ticking age redraws the row, and a deep run's saved
    // sources run to hundreds of KB.
    val sourceCount = remember(run.id, run.updatedAt) { researchSourcesOf(run).size }
    AppCard(
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = run.question,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = buildString {
                        append(researchStatusLabel(run.status))
                        append(" · ")
                        append(
                            agoLabel(
                                run.createdAt,
                                nowMs,
                                justNow = stringResource(R.string.relative_time_just_now),
                                minutesTemplate = stringResource(R.string.relative_time_minutes_ago),
                                hoursTemplate = stringResource(R.string.relative_time_hours_ago),
                                daysTemplate = stringResource(R.string.relative_time_days_ago),
                            )
                        )
                        append(" · ")
                        append(stringResource(R.string.research_history_sources, sourceCount))
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                run.stage?.takeIf { run.status == ResearchRunEntity.STATUS_RUNNING }?.let { stage ->
                    Text(
                        text = stage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.appSurfaces.onAccentContainer,
                    )
                }
            }
            IconButton(onClick = onDelete) {
                Icon(HugeIcons.Delete01, contentDescription = stringResource(R.string.delete))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ResearchReportSheet(
    run: ResearchRunEntity,
    nowMs: Long,
    onDismiss: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val sources = remember(run.id, run.updatedAt) { researchSourcesOf(run) }
    val report = run.reportMd.orEmpty()
    // Research upgrade R3.4 - the report's citations open their evidence (they did nothing here).
    var citation by remember { mutableStateOf<CitationSource?>(null) }
    citation?.let { CitationSheet(source = it, onDismissRequest = { citation = null }) }

    AppBottomSheet(onDismissRequest = onDismiss) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            contentPadding = PaddingValues(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(text = run.question, style = MaterialTheme.typography.titleMedium)
            }
            item {
                Text(
                    text = buildString {
                        append(researchStatusLabel(run.status))
                        append(" · ")
                        append(
                            agoLabel(
                                run.createdAt,
                                nowMs,
                                justNow = stringResource(R.string.relative_time_just_now),
                                minutesTemplate = stringResource(R.string.relative_time_minutes_ago),
                                hoursTemplate = stringResource(R.string.relative_time_hours_ago),
                                daysTemplate = stringResource(R.string.relative_time_days_ago),
                            )
                        )
                        run.stage?.let { append(" · $it") }
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (report.isNotBlank()) {
                // Research upgrade R3.5 - the report on its own screen (contents, sources, export).
                item {
                    val nav = LocalNavController.current
                    AppPrimaryButton(
                        onClick = {
                            onDismiss()
                            nav.navigate(Screen.ResearchReport(run.id))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.research_full_report))
                    }
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppSecondaryButton(onClick = {
                            shareResearchReport(context, run.question, portableReport(run.question, report, sources))
                        }) {
                            Icon(HugeIcons.Share01, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.size(6.dp))
                            Text(stringResource(R.string.share))
                        }
                        AppSecondaryButton(onClick = { copyResearchReport(context, report) }) {
                            Icon(HugeIcons.Copy01, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.size(6.dp))
                            Text(stringResource(R.string.copy))
                        }
                        // Jump back to the run's conversation, or start a
                        // new one seeded with the question for a follow-up.
                        val nav = LocalNavController.current
                        run.conversationId?.let { convId ->
                            AppSecondaryButton(onClick = {
                                runCatching { kotlin.uuid.Uuid.parse(convId) }.getOrNull()?.let { parsed ->
                                    onDismiss()
                                    nav.navigate(Screen.Chat(id = parsed.toString(), text = null))
                                }
                            }) {
                                Icon(HugeIcons.Message01, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.size(6.dp))
                                Text(stringResource(R.string.research_open_in_chat))
                            }
                        }
                        AppSecondaryButton(onClick = {
                            onDismiss()
                            nav.navigate(
                                Screen.Chat(
                                    id = kotlin.uuid.Uuid.random().toString(),
                                    text = run.question.base64Encode(),
                                ),
                            )
                        }) {
                            Icon(HugeIcons.Edit02, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.size(6.dp))
                            Text(stringResource(R.string.research_follow_up))
                        }
                    }
                }
                // Phase 5 - a living report (re-researched weekly, told only on change) and the
                // answer read aloud.
                item {
                    val settingsStore = org.koin.compose.koinInject<me.rerere.rikkahub.data.datastore.SettingsStore>()
                    val settingsNow by settingsStore.settingsFlow.collectAsStateWithLifecycle()
                    val watched = me.rerere.rikkahub.service.ResearchWatches.isWatched(settingsNow, run.question)
                    val eventBus = org.koin.compose.koinInject<me.rerere.rikkahub.data.event.AppEventBus>()
                    val scope = rememberCoroutineScope()
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppSecondaryButton(onClick = {
                            scope.launch {
                                if (watched) {
                                    me.rerere.rikkahub.service.ResearchWatches.unwatch(context, settingsStore, run.question)
                                } else {
                                    me.rerere.rikkahub.service.ResearchWatches.watch(context, settingsStore, run.question)
                                }
                            }
                        }) {
                            Text(stringResource(if (watched) R.string.research_watch_stop else R.string.research_watch_weekly))
                        }
                        me.rerere.rikkahub.data.ai.research.spokenSummary(report)?.let { spoken ->
                            AppSecondaryButton(onClick = {
                                scope.launch { eventBus.emit(me.rerere.rikkahub.data.event.AppEvent.Speak(spoken)) }
                            }) {
                                Text(stringResource(R.string.research_listen))
                            }
                        }
                    }
                }
                item {
                    val toaster = me.rerere.rikkahub.ui.context.LocalToaster.current
                    val resources = androidx.compose.ui.platform.LocalResources.current
                    AppCard(color = MaterialTheme.colorScheme.primaryContainer) {
                        MarkdownBlock(
                            content = report,
                            modifier = Modifier.fillMaxWidth(),
                            style = MaterialTheme.typography.bodySmall,
                            onClickCitation = { id ->
                                val source = sources.firstOrNull { it.id == id }
                                if (source != null) {
                                    citation = source.toCitationSource()
                                } else {
                                    toaster.show(resources.getString(R.string.chat_citation_unavailable))
                                }
                            },
                        )
                    }
                }
            } else {
                item {
                    Text(
                        text = stringResource(R.string.research_history_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (sources.isNotEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.tool_ui_research_sources_header),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                items(sources) { source ->
                    AppCard(
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(source.url)))
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = source.title,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = buildString {
                                append(source.domain)
                                researchReadNote(source)?.let {
                                    append(" · ")
                                    append(it)
                                }
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                    }
                }
            }
            item {
                AppDangerButton(onClick = onDelete) {
                    Icon(HugeIcons.Delete01, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(6.dp))
                    Text(stringResource(R.string.delete))
                }
            }
        }
    }
}

// ----- pure helpers ----------------------------------------------------------------------

/** "just now" / "5m ago" / "3h ago" / "6d ago" - list-level age, not a timestamp. */
internal fun agoLabel(
    createdAtMs: Long,
    nowMs: Long,
    justNow: String = "just now",
    minutesTemplate: String = "%dm ago",
    hoursTemplate: String = "%dh ago",
    daysTemplate: String = "%dd ago",
): String {
    val elapsed = (nowMs - createdAtMs).coerceAtLeast(0L)
    val minutes = elapsed / 60_000
    return when {
        minutes < 1 -> justNow
        minutes < 60 -> minutesTemplate.format(minutes)
        minutes < 60 * 24 -> hoursTemplate.format(minutes / 60)
        else -> daysTemplate.format(minutes / (60 * 24))
    }
}

@Composable
internal fun researchStatusLabel(status: String): String = stringResource(
    when (status) {
        ResearchRunEntity.STATUS_SUCCEEDED -> R.string.runs_status_succeeded
        ResearchRunEntity.STATUS_PARTIAL -> R.string.runs_status_partial
        ResearchRunEntity.STATUS_FAILED -> R.string.runs_status_failed
        ResearchRunEntity.STATUS_PLANNED -> R.string.research_status_planned
        else -> R.string.runs_status_running
    },
)

/** How a source was read, when that is worth saying: not opened, rendered, a free or archived copy. */
@Composable
internal fun researchReadNote(source: ResearchSource): String? = when {
    source.readError != null -> stringResource(R.string.research_not_read)
    source.readVia == "render" -> stringResource(R.string.research_rendered)
    source.readVia == "open_access" -> stringResource(R.string.research_read_open_copy)
    source.readVia == "archive" -> stringResource(R.string.research_read_archive)
    else -> null
}

internal fun researchSourcesOf(run: ResearchRunEntity): List<ResearchSource> =
    run.sourcesJson?.let { raw ->
        runCatching {
            JsonInstant.decodeFromString(ListSerializer(ResearchSource.serializer()), raw)
        }.getOrNull()
    }.orEmpty()

internal fun shareResearchReport(context: Context, question: String, report: String) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, question)
        putExtra(Intent.EXTRA_TEXT, report)
    }
    context.startActivity(Intent.createChooser(intent, null))
}

internal fun copyResearchReport(context: Context, report: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("research", report))
    Toast.makeText(context, R.string.copy, Toast.LENGTH_SHORT).show()
}

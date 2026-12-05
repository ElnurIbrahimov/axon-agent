package me.rerere.rikkahub.ui.pages.setting.scheduledjobs

import androidx.compose.ui.Alignment
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppSnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.base64Encode
import me.rerere.rikkahub.utils.formatRelativeAgo
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.Switch

@Composable
fun ScheduledJobDetailScreen(
    jobId: String,
    vm: ScheduledJobsViewModel = koinViewModel(),
) {
    val nav = LocalNavController.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var job by remember { mutableStateOf<ScheduledJobEntity?>(null) }
    var history by remember { mutableStateOf<List<ScheduledJobRunEntity>>(emptyList()) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(jobId) {
        job = vm.get(jobId)
        history = vm.history(jobId)
    }

    val current = job
    if (current == null) {
        AppPage(title = stringResource(R.string.setting_page_scheduled_jobs)) { padding ->
            Column(modifier = Modifier.padding(padding).fillMaxSize()) {
                Text(
                    text = stringResource(R.string.setting_page_scheduled_jobs_empty),
                    modifier = Modifier.padding(vertical = 16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    AppConfirmDialog(
        show = showDeleteConfirm,
        title = stringResource(R.string.setting_page_scheduled_jobs_delete_confirm_title),
        confirmText = stringResource(R.string.setting_page_scheduled_jobs_delete_confirm_yes),
        dismissText = stringResource(R.string.setting_page_scheduled_jobs_delete_confirm_no),
        onConfirm = {
            showDeleteConfirm = false
            vm.delete(current.id) { nav.popBackStack() }
        },
        onDismiss = { showDeleteConfirm = false },
        destructive = true,
    ) {
        Text(stringResource(R.string.setting_page_scheduled_jobs_delete_confirm_body))
    }

    AppPage(
        title = current.name,
        // Sticky bottom bar so Run-now / Edit / Delete stay reachable as history grows.
        // Flat on the paper, like the page bar (no tonal tint).
        bottomBar = {
            androidx.compose.material3.Surface(
                color = CustomColors.topBarColors.containerColor,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    AppPrimaryButton(onClick = {
                        scope.launch {
                            val outcome = vm.runNow(current.id)
                            history = vm.history(current.id)
                            job = vm.get(current.id)
                            val msgRes = when (outcome) {
                                ScheduledJobsViewModel.RunNowOutcome.Fired ->
                                    R.string.setting_page_scheduled_jobs_run_now_fired
                                ScheduledJobsViewModel.RunNowOutcome.Disabled ->
                                    R.string.setting_page_scheduled_jobs_run_now_disabled
                                ScheduledJobsViewModel.RunNowOutcome.NotFound ->
                                    R.string.setting_page_scheduled_jobs_run_now_not_found
                            }
                            snackbarHostState.showSnackbar(ctx.getString(msgRes))
                        }
                    }) {
                        Text(stringResource(R.string.setting_page_scheduled_jobs_run_now))
                    }
                    AppQuietButton(onClick = {
                        nav.navigate(
                            Screen.Chat(
                                id = kotlin.uuid.Uuid.random().toString(),
                                text = ctx.getString(
                                    R.string.setting_page_scheduled_jobs_edit_prefill,
                                    current.name,
                                    current.id,
                                ).base64Encode(),
                            )
                        )
                    }) {
                        Text(stringResource(R.string.setting_page_scheduled_jobs_edit))
                    }
                    AppQuietButton(onClick = { showDeleteConfirm = true }) {
                        Text(
                            stringResource(R.string.setting_page_scheduled_jobs_delete),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
        snackbarHost = { AppSnackbarHost(snackbarHostState) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            // The parked-run policy: "ask" turns blocked tools into an
            // approve/deny notification instead of a silent step failure.
            item {
                SectionHeader(stringResource(R.string.setting_page_scheduled_jobs_policy))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.setting_page_scheduled_jobs_ask_policy))
                        Text(
                            stringResource(R.string.setting_page_scheduled_jobs_ask_policy_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = current.askPolicy == "ask",
                        // The switch edits the job, which cancels its pins: re-read both.
                        onCheckedChange = { ask -> scope.launch { vm.setAskPolicy(current.id, ask); job = vm.get(current.id) } },
                    )
                }
            }
            item {
                SectionHeader(stringResource(R.string.pins_section_title))
                PinnedApprovalsSection(jobId = current.id, refreshKey = current)
            }
            current.description?.takeIf { it.isNotBlank() }?.let { desc ->
                item {
                    SectionHeader(stringResource(R.string.setting_page_scheduled_jobs_section_description))
                    Text(desc, style = MaterialTheme.typography.bodyMedium)
                }
            }
            item {
                SectionHeader(stringResource(R.string.setting_page_scheduled_jobs_section_schedule))
                Text(summariseSchedule(current))
                current.timezone?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        stringResource(R.string.setting_page_scheduled_jobs_schedule_tz, it),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                current.startAtUnixMs?.let {
                    Text(
                        stringResource(R.string.setting_page_scheduled_jobs_schedule_starts, formatAbsoluteForDetail(it)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                current.endAtUnixMs?.let {
                    Text(
                        stringResource(R.string.setting_page_scheduled_jobs_schedule_ends, formatAbsoluteForDetail(it)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            item {
                SectionHeader(stringResource(R.string.setting_page_scheduled_jobs_section_what_runs))
                Text(modeLabel(current))
                if (current.mode == "llm") {
                    current.prompt?.takeIf { it.isNotBlank() }?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier
                                .padding(top = 6.dp)
                                .fillMaxWidth()
                                .background(
                                    MaterialTheme.colorScheme.surfaceContainerLowest,
                                    MaterialTheme.shapes.extraSmall,
                                )
                                .padding(8.dp),
                        )
                    }
                } else {
                    val actions = remember(current.actionsJson) { parseActions(current.actionsJson) }
                    if (actions.isEmpty()) {
                        Text(
                            stringResource(R.string.setting_page_scheduled_jobs_no_actions),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(top = 6.dp),
                        ) {
                            actions.forEachIndexed { idx, a -> ActionRow(idx + 1, a) }
                        }
                    }
                }
            }
            item {
                SectionHeader(stringResource(R.string.setting_page_scheduled_jobs_section_stats))
                StatsBlock(current)
            }
            item {
                SectionHeader(stringResource(R.string.setting_page_scheduled_jobs_section_history))
                // A one-line health summary above the raw history list.
                if (history.isNotEmpty()) {
                    val recent = history.take(5)
                    val ok = recent.count { it.outcome == "success" }
                    Text(
                        stringResource(
                            R.string.setting_page_scheduled_jobs_health_line,
                            ok,
                            recent.size - ok,
                            recent.size,
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (history.isEmpty()) {
                    Text(stringResource(R.string.setting_page_scheduled_jobs_history_empty))
                } else {
                    val rel = relativeStrings()
                    val nowMs by rememberTickingNowMs()
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (r in history) {
                            val ago = formatRelativeAgo(r.startedAtMs, nowMs, rel)
                            val label = when (r.outcome) {
                                "success" -> stringResource(R.string.cron_run_outcome_success)
                                "concurrent_skip" -> stringResource(R.string.cron_run_outcome_concurrent_skip)
                                "skipped_catchup" -> stringResource(R.string.cron_run_outcome_skipped_catchup)
                                "skipped_quiet" -> stringResource(R.string.cron_run_outcome_skipped_quiet)
                                "skipped_paused" -> stringResource(R.string.cron_run_outcome_skipped_paused)
                                "skipped_cap" -> stringResource(R.string.cron_run_outcome_skipped_cap)
                                "process_killed_replay" -> stringResource(R.string.cron_run_outcome_process_killed_replay)
                                "timed_out" -> stringResource(R.string.cron_run_outcome_timed_out)
                                else -> r.outcome
                            }
                            val late = me.rerere.rikkahub.service.runLateMinutes(r.scheduledAtMs, r.startedAtMs, r.outcome)
                                ?.let { stringResource(R.string.cron_run_late, me.rerere.rikkahub.service.formatLateness(it)) }
                            val line = "$ago — $label" +
                                (late?.let { " — $it" } ?: "") +
                                (r.errorMessage?.let { " — ${it.take(60)}" } ?: "")
                            Text(line, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            // Run now / Edit / Delete moved to the page's bottomBar so they stay
            // pinned and visible regardless of how long the history grows.
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    // Small accent text: onAccentContainer keeps 4.5:1 on the paper, where primary does not.
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.appSurfaces.onAccentContainer,
        modifier = Modifier.padding(bottom = 4.dp),
    )
}

private data class ParsedAction(val tool: String, val argsBlock: String)

/**
 * Parse the actions JSON the LLM stored. We don't ship the LLM's WorkflowAction model
 * here — the cron-jobs side stores raw JSON — so we render it best-effort: tool name on
 * the header line, args dump in a "show args" expand.
 */
private fun parseActions(actionsJson: String?): List<ParsedAction> {
    if (actionsJson.isNullOrBlank()) return emptyList()
    return runCatching {
        val arr = Json.parseToJsonElement(actionsJson) as? JsonArray ?: return emptyList()
        arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val tool = obj["tool"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val args = obj["args"]?.toString().orEmpty()
            ParsedAction(tool, args)
        }
    }.getOrDefault(emptyList())
}

@Composable
private fun ActionRow(index: Int, action: ParsedAction) {
    var expanded by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surfaceContainerLowest,
                MaterialTheme.shapes.extraSmall,
            )
            .padding(8.dp),
    ) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("$index. ", style = MaterialTheme.typography.bodyMedium)
            Text(
                action.tool,
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            )
        }
        if (action.argsBlock.isNotBlank() && action.argsBlock != "{}") {
            val expandActionLabel = if (expanded) stringResource(R.string.code_block_collapse) else stringResource(R.string.code_block_expand)
            AppQuietButton(
                onClick = { expanded = !expanded },
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                modifier = Modifier.semantics {
                    contentDescription = "$index. ${action.tool} ($expandActionLabel)"
                }
            ) {
                Text(
                    if (expanded) stringResource(R.string.setting_page_scheduled_jobs_hide_args)
                    else stringResource(R.string.setting_page_scheduled_jobs_show_args),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (expanded) {
                Text(
                    action.argsBlock,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun StatsBlock(job: ScheduledJobEntity) {
    val rel = relativeStrings()
    val nowMs by rememberTickingNowMs()
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val lastRun = job.lastRunAtMs?.let {
            stringResource(
                R.string.setting_page_scheduled_jobs_stat_last_run,
                formatRelativeAgo(it, nowMs, rel),
            )
        } ?: stringResource(R.string.setting_page_scheduled_jobs_stat_last_run_never)
        Text(lastRun, style = MaterialTheme.typography.bodySmall)

        // A paused/expired job kept rendering its stale persisted timestamp while
        // the tools reported the correct computed null; render the same computed value (null
        // when disabled = unscheduled) so UI and tool agree.
        val computedNext = if (job.enabled) {
            me.rerere.rikkahub.service.CronJobScheduler.nextRunMs(job, nowMs)
        } else {
            null
        }
        val nextRun = computedNext?.let {
            stringResource(
                R.string.setting_page_scheduled_jobs_stat_next_run,
                formatAbsoluteForDetail(it),
            )
        } ?: stringResource(R.string.setting_page_scheduled_jobs_stat_next_run_unscheduled)
        Text(nextRun, style = MaterialTheme.typography.bodySmall)

        val runs = job.maxRuns?.let {
            stringResource(R.string.setting_page_scheduled_jobs_stat_runs_capped, job.runsSoFar, it)
        } ?: stringResource(R.string.setting_page_scheduled_jobs_stat_runs, job.runsSoFar)
        Text(runs, style = MaterialTheme.typography.bodySmall)

        if (job.scheduleType == "cron") {
            Text(
                stringResource(R.string.setting_page_scheduled_jobs_stat_catchup, job.catchup),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

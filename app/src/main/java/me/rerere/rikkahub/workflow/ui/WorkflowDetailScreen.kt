package me.rerere.rikkahub.workflow.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.base64Encode
import me.rerere.rikkahub.utils.formatRelativeAgo
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.workflow.model.WorkflowAction
import me.rerere.rikkahub.workflow.model.WorkflowRun
import me.rerere.rikkahub.workflow.repository.WorkflowRepository.Loaded
import org.koin.androidx.compose.koinViewModel
import me.rerere.rikkahub.ui.components.ui.AppQuietButton

@Composable
fun WorkflowDetailScreen(
    workflowId: String,
    vm: WorkflowsViewModel = koinViewModel(),
) {
    val nav = LocalNavController.current
    // Resources that follow configuration changes (lint LocalContextGetResourceValueCall).
    val res = androidx.compose.ui.platform.LocalResources.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var loaded by remember { mutableStateOf<Loaded?>(null) }
    var history by remember { mutableStateOf<List<WorkflowRun>>(emptyList()) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<me.rerere.rikkahub.workflow.execution.WorkflowActionRunner.RunResult?>(null) }
    val testGate = remember { OneAtATime() }
    val runNowGate = remember { OneAtATime() }
    val context = androidx.compose.ui.platform.LocalContext.current

    // SOTA plan 5.1 - the Operate HUD: visible while a run for this workflow exists,
    // dismissible locally, re-shown when a new run starts.
    val activeRuns by vm.activeRuns.collectAsStateWithLifecycle()
    val liveRun = activeRuns[workflowId]
    var operateHidden by remember { mutableStateOf(false) }
    LaunchedEffect(liveRun?.startedAtMs) {
        operateHidden = false
    }

    LaunchedEffect(workflowId) {
        loaded = vm.get(workflowId)
        history = vm.history(workflowId)
    }

    liveRun?.let { live ->
        if (!operateHidden) {
            OperateSessionSheet(
                run = live,
                onAbort = { vm.abort(workflowId) },
                onDismiss = { operateHidden = true },
            )
        }
    }

    val currentLoaded = loaded
    if (currentLoaded == null) {
        AppPage(title = stringResource(R.string.setting_page_workflows)) { padding ->
            Column(modifier = Modifier.padding(padding).fillMaxSize()) {
                Text(
                    text = stringResource(R.string.setting_page_workflows_empty),
                    modifier = Modifier.padding(vertical = 16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    AppConfirmDialog(
        show = showDeleteConfirm,
        title = stringResource(R.string.setting_page_workflow_detail_delete_confirm_title),
        confirmText = stringResource(R.string.setting_page_workflow_detail_delete_confirm_yes),
        dismissText = stringResource(R.string.setting_page_workflow_detail_delete_confirm_no),
        onConfirm = {
            showDeleteConfirm = false
            vm.delete(currentLoaded.entity.id) {
                nav.popBackStack()
            }
        },
        onDismiss = { showDeleteConfirm = false },
        destructive = true,
    ) {
        Text(stringResource(R.string.setting_page_workflow_detail_delete_confirm_body))
    }

    testResult?.let { result ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { testResult = null },
            title = { Text(stringResource(R.string.workflow_test_run_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    result.steps.forEach { step ->
                        Column {
                            Text(
                                text = "${step.index + 1}. ${step.tool} \u00b7 " + stringResource(
                                    when (step.status) {
                                        "ok" -> R.string.workflow_step_ok
                                        "skipped" -> R.string.workflow_step_skipped
                                        "stubbed" -> R.string.workflow_step_stubbed
                                        "continued" -> R.string.workflow_step_continued
                                        else -> R.string.workflow_step_failed
                                    }
                                ),
                                style = MaterialTheme.typography.labelLarge,
                            )
                            if (step.detail.isNotBlank()) {
                                Text(
                                    text = step.detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    result.error?.let {
                        Text(text = it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                AppQuietButton(onClick = { testResult = null }) { Text(stringResource(R.string.workflow_test_run_close)) }
            },
        )
    }

    AppPage(
        title = currentLoaded.entity.name,
        // Sticky bottom bar — keeps Run-now / Edit / Delete reachable as history grows.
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
                    AppPrimaryButton(enabled = !runNowGate.busy, onClick = {
                        scope.launch {
                            val outcome = runNowGate.run { vm.runNow(currentLoaded.entity.id) } ?: return@launch
                            history = vm.history(currentLoaded.entity.id)
                            loaded = vm.get(currentLoaded.entity.id)
                            snackbarHostState.showSnackbar(
                                outcome.fold(
                                    { res.getString(R.string.setting_page_workflow_detail_run_now_done, it.status.name) },
                                    { res.getString(R.string.workflow_action_failed, it.message ?: it::class.simpleName.orEmpty()) },
                                ),
                            )
                        }
                    }) {
                        Text(stringResource(R.string.setting_page_workflow_detail_run_now))
                    }
                    AppQuietButton(onClick = {
                        nav.navigate(Screen.Chat(
                            id = kotlin.uuid.Uuid.random().toString(),
                            text = res.getString(
                                R.string.setting_page_workflow_detail_edit_prefill,
                                currentLoaded.entity.name,
                            ).base64Encode(),
                        ))
                    }) {
                        Text(stringResource(R.string.setting_page_workflow_detail_edit))
                    }
                    // P9e - one tap on the home screen runs it.
                    if (WorkflowShortcuts.supported(context)) {
                        AppQuietButton(onClick = {
                            val asked = WorkflowShortcuts.pin(context, currentLoaded.entity.id, currentLoaded.entity.name)
                            if (!asked) scope.launch { snackbarHostState.showSnackbar(res.getString(R.string.workflow_shortcut_failed)) }
                        }) {
                            Text(stringResource(R.string.workflow_shortcut_pin))
                        }
                    }
                    AppQuietButton(onClick = { showDeleteConfirm = true }) {
                        Text(
                            stringResource(R.string.setting_page_workflow_detail_delete),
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
            // Phase 3 - check it without side effects, and hand a failure to the agent.
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppQuietButton(
                        enabled = !testGate.busy,
                        onClick = {
                            scope.launch {
                                testGate.run { vm.dryRun(currentLoaded.entity.id) }
                                    ?.onSuccess { testResult = it }
                                    ?.onFailure {
                                        snackbarHostState.showSnackbar(
                                            res.getString(R.string.workflow_action_failed, it.message ?: it::class.simpleName.orEmpty()),
                                        )
                                    }
                            }
                        },
                    ) {
                        Text(stringResource(if (testGate.busy) R.string.workflow_test_running else R.string.workflow_test_run))
                    }
                    val lastError = currentLoaded.entity.lastRunError
                    if (currentLoaded.entity.lastRunStatus == "FAILED" && !lastError.isNullOrBlank()) {
                        val fixPrefill = stringResource(
                            R.string.workflow_fix_prefill,
                            currentLoaded.entity.name,
                            currentLoaded.entity.id,
                            lastError,
                        )
                        AppQuietButton(onClick = {
                            nav.navigate(Screen.Chat(
                                id = kotlin.uuid.Uuid.random().toString(),
                                text = fixPrefill.base64Encode(),
                            ))
                        }) {
                            Text(stringResource(R.string.workflow_fix_it))
                        }
                    }
                }
            }

            // Description
            currentLoaded.definition.description?.takeIf { it.isNotBlank() }?.let { desc ->
                item {
                    SectionHeader(stringResource(R.string.setting_page_workflow_detail_section_description))
                    Text(desc, style = MaterialTheme.typography.bodyMedium)
                }
            }
            // Trigger
            item {
                SectionHeader(stringResource(R.string.setting_page_workflow_detail_section_trigger))
                Text(oneLineTriggerSummary(currentLoaded.definition))
            }
            // Conditions
            item {
                SectionHeader(stringResource(R.string.setting_page_workflow_detail_section_conditions))
                if (currentLoaded.definition.conditions.isEmpty()) {
                    Text(stringResource(R.string.setting_page_workflow_detail_no_conditions))
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (c in currentLoaded.definition.conditions) {
                            Text("• ${conditionLine(c)}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            // Actions
            item {
                SectionHeader(stringResource(R.string.setting_page_workflow_detail_section_actions))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((idx, a) in currentLoaded.definition.actions.withIndex()) {
                        ActionRow(idx + 1, a)
                    }
                }
            }
            // Stats
            item {
                SectionHeader(stringResource(R.string.setting_page_workflow_detail_section_stats))
                StatsBlock(currentLoaded)
            }
            // History
            item {
                SectionHeader(stringResource(R.string.setting_page_workflow_detail_section_history))
                if (history.isEmpty()) {
                    Text(stringResource(R.string.setting_page_workflow_detail_history_empty))
                } else {
                    val rel = relativeStrings()
                    val nowMs by rememberTickingNowMs()
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (r in history) {
                            val ago = formatRelativeAgo(r.firedAtMs, nowMs, rel)
                            val line = "$ago — ${r.status.name}" +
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

@Composable
private fun ActionRow(index: Int, action: WorkflowAction) {
    var expanded by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surfaceVariant,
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
            Text(" (${action.timeoutSeconds}s)", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp))
        }
        if (action.args.isNotEmpty()) {
            AppQuietButton(onClick = { expanded = !expanded },
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                Text(if (expanded) "hide args" else "show args",
                    style = MaterialTheme.typography.bodySmall)
            }
            if (expanded) {
                Text(
                    action.args.toString(),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun StatsBlock(loaded: Loaded) {
    val rel = relativeStrings()
    val nowMs by rememberTickingNowMs()
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val lastRunText = loaded.entity.lastRunAtMs?.let {
            stringResource(R.string.setting_page_workflow_detail_stat_last_run, formatRelativeAgo(it, nowMs, rel))
        } ?: stringResource(R.string.setting_page_workflow_detail_stat_last_run_never)
        Text(lastRunText, style = MaterialTheme.typography.bodySmall)
        Text(
            stringResource(R.string.setting_page_workflow_detail_stat_runs_today, loaded.entity.runsTodayCount),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            if (loaded.definition.cooldownSeconds == 0)
                stringResource(R.string.setting_page_workflow_detail_stat_cooldown_none)
            else
                stringResource(R.string.setting_page_workflow_detail_stat_cooldown, loaded.definition.cooldownSeconds),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            loaded.definition.maxRunsPerDay?.let {
                stringResource(R.string.setting_page_workflow_detail_stat_daily_cap, it)
            } ?: stringResource(R.string.setting_page_workflow_detail_stat_daily_cap_unlimited),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

private fun conditionLine(c: me.rerere.rikkahub.workflow.model.ConditionSpec): String {
    val base = when (c) {
        is me.rerere.rikkahub.workflow.model.ConditionSpec.TimeBetween -> "between ${c.start} and ${c.end}"
        is me.rerere.rikkahub.workflow.model.ConditionSpec.TimeAfterSunset -> "after sunset" +
            if (c.offsetMinutes != 0) " (${c.offsetMinutes}m offset)" else ""
        is me.rerere.rikkahub.workflow.model.ConditionSpec.TimeBeforeSunrise -> "before sunrise" +
            if (c.offsetMinutes != 0) " (${c.offsetMinutes}m offset)" else ""
        is me.rerere.rikkahub.workflow.model.ConditionSpec.DayOfWeekIn -> "day(s) ${c.days.joinToString(",")}"
        is me.rerere.rikkahub.workflow.model.ConditionSpec.WifiSsidIs -> "WiFi is ${c.ssid}"
        is me.rerere.rikkahub.workflow.model.ConditionSpec.WifiSsidIn -> "WiFi in ${c.ssids.joinToString(",")}"
        is me.rerere.rikkahub.workflow.model.ConditionSpec.BatteryAbove -> "battery > ${c.percent}%"
        is me.rerere.rikkahub.workflow.model.ConditionSpec.BatteryBelow -> "battery < ${c.percent}%"
        is me.rerere.rikkahub.workflow.model.ConditionSpec.IsCharging -> "charging"
        is me.rerere.rikkahub.workflow.model.ConditionSpec.IsNotCharging -> "not charging"
        is me.rerere.rikkahub.workflow.model.ConditionSpec.ForegroundAppIs -> "foreground app = ${c.packageName}"
        is me.rerere.rikkahub.workflow.model.ConditionSpec.ForegroundAppIn -> "foreground in ${c.packageNames.size} pkgs"
        is me.rerere.rikkahub.workflow.model.ConditionSpec.ScreenIsOn -> "screen on"
        is me.rerere.rikkahub.workflow.model.ConditionSpec.ScreenIsOff -> "screen off"
    }
    return if (c.invert) "NOT ($base)" else base
}

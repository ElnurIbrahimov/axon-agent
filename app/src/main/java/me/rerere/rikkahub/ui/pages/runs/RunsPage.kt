package me.rerere.rikkahub.ui.pages.runs

import me.rerere.rikkahub.ui.components.ui.EmptyState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import me.rerere.rikkahub.ui.components.ui.AppFilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.delay
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.hugeicons.stroke.MagicWand01
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.hugeicons.stroke.Message01
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Robot01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.subagent.SubAgentRun
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppSectionHeader
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.only
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel

/**
 * Settings → Agent activity: the live board + history over the unified `agent_runs`
 * ledger. Cancel works for live sub-agent and research rows (the kinds with a real
 * handle); "Open" maps each kind to its natural destination (chat / job detail /
 * workflow detail); cron rows can be re-fired. Rows are fully tappable when they have a
 * destination.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RunsBody(
    padding: PaddingValues,
    /** The research runs, shown in place of the run list while the Research kind is picked. */
    research: @Composable (PaddingValues) -> Unit,
    /** Opens on this kind ("research" from a research notice). */
    initialKind: String? = null,
    vm: RunsViewModel = koinViewModel(),
) {
    val nav = LocalNavController.current
    val toaster = LocalToaster.current
    val inFlight by vm.inFlight.collectAsStateWithLifecycle()
    val history by vm.history.collectAsStateWithLifecycle()
    val kindFilter by vm.kindFilter.collectAsStateWithLifecycle()
    val subAgentRuns by vm.subAgentRuns.collectAsStateWithLifecycle()

    // One ticking clock so live elapsed labels advance without per-row effects.
    // 08-P3 - gated to in-flight rows: an idle page used to recompose every second forever
    // for labels that only matter while something is still running.
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val hasInFlight = inFlight.isNotEmpty()
    LaunchedEffect(hasInFlight) {
        if (!hasInFlight) return@LaunchedEffect
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1_000)
        }
    }

    val firedLabel = stringResource(R.string.runs_toast_fired)
    val notFoundLabel = stringResource(R.string.runs_toast_job_unavailable)
    // A disabled job EXISTS; the VM already distinguishes it.
    val disabledLabel = stringResource(R.string.runs_toast_job_disabled)
    // A stale/finished research run no longer blindly stop-generates.
    val staleRunLabel = stringResource(R.string.runs_toast_run_stale)

    LaunchedEffect(initialKind) {
        AgentRunKind.fromWire(initialKind)?.let { vm.setKindFilter(it) }
    }

    // The kind chips stay at the top; the Research chip swaps in the research list (its report
    // sheet, delete and the clear-finished action live there).
    val sides = padding.only(start = true, end = true)
    Column(modifier = Modifier.fillMaxSize().padding(padding.only(top = true))) {
        // Horizontally scrollable: 7 chips never fit one screen width, and a plain
        // Row squeezes the trailing chips to zero width (labels wrap per character).
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = sides + PaddingValues(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                AppFilterChip(
                    selected = kindFilter == null,
                    onClick = { vm.setKindFilter(null) },
                    label = { Text(stringResource(R.string.runs_filter_all)) },
                )
            }
            items(AgentRunKind.entries.toList()) { kind ->
                AppFilterChip(
                    selected = kindFilter == kind,
                    onClick = { vm.setKindFilter(kind) },
                    label = { Text(kindLabel(kind)) },
                )
            }
        }
        if (kindFilter == AgentRunKind.Research) {
            research(padding.only(start = true, end = true, bottom = true))
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = padding.only(bottom = true) + PaddingValues(bottom = 32.dp),
            ) {
                if (inFlight.isNotEmpty()) {
                    item { AppSectionHeader(stringResource(R.string.runs_in_flight), Modifier.padding(sides)) }
                    items(inFlight, key = { "live-${it.id}" }) { run ->
                        RunRow(
                            run = run,
                            subAgent = subAgentRuns[run.domainId],
                            nowMs = nowMs,
                            modifier = Modifier.padding(sides),
                            onOpen = { agentRunDestination(run)?.let { screen -> nav.navigate(screen) } },
                            onCancel = {
                                vm.cancelRun(run) {
                                    toaster.show(staleRunLabel, type = ToastType.Warning)
                                }
                            },
                            onRerun = {
                                vm.rerunCron(run) { outcome ->
                                    toaster.show(
                                        when (outcome) {
                                            RunsViewModel.RerunOutcome.Fired -> firedLabel
                                            RunsViewModel.RerunOutcome.Disabled -> disabledLabel
                                            else -> notFoundLabel
                                        },
                                        type = if (outcome == RunsViewModel.RerunOutcome.Fired) ToastType.Success else ToastType.Warning,
                                    )
                                }
                            },
                        )
                    }
                }

                item { AppSectionHeader(stringResource(R.string.runs_history), Modifier.padding(sides)) }
                if (history.isEmpty() && inFlight.isEmpty()) {
                    item {
                        EmptyState(
                            icon = HugeIcons.Robot01,
                            text = stringResource(R.string.runs_empty),
                            modifier = Modifier
                                .padding(sides)
                                .padding(top = 48.dp),
                        )
                    }
                } else {
                    items(history, key = { it.id }) { run ->
                        RunRow(
                            run = run,
                            subAgent = subAgentRuns[run.domainId],
                            nowMs = nowMs,
                            modifier = Modifier.padding(sides),
                            onOpen = { agentRunDestination(run)?.let { screen -> nav.navigate(screen) } },
                            onCancel = {
                                vm.cancelRun(run) {
                                    toaster.show(staleRunLabel, type = ToastType.Warning)
                                }
                            },
                            onRerun = {
                                vm.rerunCron(run) { outcome ->
                                    toaster.show(
                                        when (outcome) {
                                            RunsViewModel.RerunOutcome.Fired -> firedLabel
                                            RunsViewModel.RerunOutcome.Disabled -> disabledLabel
                                            else -> notFoundLabel
                                        },
                                        type = if (outcome == RunsViewModel.RerunOutcome.Fired) ToastType.Success else ToastType.Warning,
                                    )
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RunRow(
    run: AgentRun,
    subAgent: SubAgentRun?,
    nowMs: Long,
    onOpen: () -> Unit,
    onCancel: () -> Unit,
    onRerun: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val kind = agentRunKind(run)
    val status = agentRunStatus(run)
    AppCard(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        contentPadding = PaddingValues(0.dp),
    ) {
        Row(
            // improvement I5.1 - the whole row opens now (the trailing arrow was the only
            // affordance); inner IconButtons still consume their own taps first.
            modifier = Modifier
                .then(if (agentRunDestination(run) != null) Modifier.clickable(onClick = onOpen) else Modifier)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.appSurfaces.raised,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ) {
                Icon(
                    imageVector = kindIcon(kind),
                    contentDescription = null,
                    modifier = Modifier
                        .padding(8.dp)
                        .size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = agentRunLabel(run) ?: kindLabel(kind),
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = buildString {
                        append(kindLabel(kind))
                        append(" · ")
                        append(statusLabel(status))
                        run.startedAtMs?.let {
                            append(" · ")
                            append(elapsedLabel(it, elapsedEndMs(run), nowMs))
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = statusColor(status),
                )
                if (subAgent != null && (subAgent.tripCount > 0 || subAgent.tokensIn > 0 || subAgent.tokensOut > 0)) {
                    Text(
                        text = "${subAgent.tripCount}/${subAgent.maxTrips} trips · ↑ ${formatTokenCount(subAgent.tokensIn)} ↓ ${formatTokenCount(subAgent.tokensOut)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!status.isTerminal) {
                    agentRunStage(run)?.let { stage ->
                        Text(
                            text = stage,
                            style = MaterialTheme.typography.bodySmall,
                            // Small text: the accent text colour reads on the card where primary would not.
                            color = MaterialTheme.appSurfaces.onAccentContainer,
                        )
                    }
                }
                run.lastError?.takeIf { status == AgentRunStatus.failed || status == AgentRunStatus.process_lost }
                    ?.let { error ->
                        Text(
                            text = error,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
            }
            if (canCancelRun(run)) {
                IconButton(onClick = onCancel) {
                    Icon(
                        imageVector = HugeIcons.Cancel01,
                        contentDescription = stringResource(R.string.runs_action_cancel),
                    )
                }
            }
            if (canRerunRun(run)) {
                IconButton(onClick = onRerun) {
                    Icon(
                        imageVector = HugeIcons.Refresh01,
                        contentDescription = stringResource(R.string.runs_action_rerun),
                    )
                }
            }
            if (agentRunDestination(run) != null) {
                IconButton(onClick = onOpen) {
                    Icon(
                        imageVector = HugeIcons.ArrowRight01,
                        contentDescription = stringResource(R.string.runs_action_open),
                    )
                }
            }
        }
    }
}

@Composable
private fun statusColor(status: AgentRunStatus) = when (status) {
    AgentRunStatus.failed, AgentRunStatus.process_lost -> MaterialTheme.colorScheme.error
    // Green, not primary: in Clay, primary and error are both terracotta-red.
    AgentRunStatus.succeeded -> MaterialTheme.appSurfaces.success
    AgentRunStatus.cancelled -> MaterialTheme.colorScheme.onSurfaceVariant
    else -> MaterialTheme.colorScheme.tertiary
}

private fun kindIcon(kind: AgentRunKind?): ImageVector = when (kind) {
    AgentRunKind.Cron -> HugeIcons.Clock02
    AgentRunKind.Workflow -> HugeIcons.Play
    AgentRunKind.SubAgent -> HugeIcons.Robot01
    AgentRunKind.Telegram -> HugeIcons.Message01
    AgentRunKind.ExternalAutomation -> HugeIcons.MagicWand01
    AgentRunKind.Research -> HugeIcons.GlobalSearch
    null -> HugeIcons.Tools
}

@Composable
private fun kindLabel(kind: AgentRunKind?): String = stringResource(
    when (kind) {
        AgentRunKind.Cron -> R.string.runs_kind_cron
        AgentRunKind.Workflow -> R.string.runs_kind_workflow
        AgentRunKind.SubAgent -> R.string.runs_kind_subagent
        AgentRunKind.Telegram -> R.string.runs_kind_telegram
        AgentRunKind.ExternalAutomation -> R.string.runs_kind_external
        AgentRunKind.Research -> R.string.runs_kind_research
        null -> R.string.runs_kind_unknown
    },
)

@Composable
private fun statusLabel(status: AgentRunStatus): String = stringResource(
    when (status) {
        AgentRunStatus.queued -> R.string.runs_status_queued
        AgentRunStatus.awaiting_approval -> R.string.runs_status_awaiting
        AgentRunStatus.running -> R.string.runs_status_running
        AgentRunStatus.succeeded -> R.string.runs_status_succeeded
        AgentRunStatus.failed -> R.string.runs_status_failed
        AgentRunStatus.cancelled -> R.string.runs_status_cancelled
        AgentRunStatus.process_lost -> R.string.runs_status_process_lost
    },
)

/** Wire-string variants for surfaces that hold the raw entity (search index rows, ledgers). */
@Composable
internal fun agentRunKindLabel(kindWire: String?): String {
    val parsed = AgentRunKind.fromWire(kindWire)
    return if (parsed != null) kindLabel(parsed) else kindWire ?: stringResource(R.string.runs_kind_unknown)
}

@Composable
internal fun agentRunStatusLabel(statusWire: String?): String {
    val parsed = AgentRunStatus.entries.firstOrNull { it.name == statusWire }
    return if (parsed != null) statusLabel(parsed) else statusWire.orEmpty()
}

package me.rerere.rikkahub.workflow.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.KeepScreenOn
import me.rerere.rikkahub.workflow.execution.WorkflowEngine
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppQuietButton

/**
 * SOTA plan 5.1 - the Operate HUD: watches one live run (current step, progress, abort).
 * Dismissing hides the sheet; the run itself keeps going (the durable history row is the
 * record of truth) until it finishes or is aborted.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OperateSessionSheet(
    run: WorkflowEngine.LiveRun,
    onAbort: () -> Unit,
    onDismiss: () -> Unit,
) {
    KeepScreenOn()
    AppBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = run.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = if (run.total > 0) {
                            stringResource(R.string.operate_step_progress, (run.currentIndex + 1).coerceAtLeast(1), run.total)
                        } else {
                            stringResource(R.string.operate_running)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (run.status == "running") {
                    AppQuietButton(onClick = onAbort, accent = true) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.operate_abort))
                    }
                } else {
                    Text(
                        text = stringResource(statusLabelRes(run.status)),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.size(8.dp))
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(run.tools) { idx, tool ->
                    val phase = stepPhaseFor(run, idx)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "${idx + 1}.",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.width(24.dp),
                        )
                        Text(
                            text = tool,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (phase == "pending") {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = stringResource(stepPhaseLabelRes(phase)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            run.detail?.takeIf { it.isNotBlank() }?.let { detail ->
                Spacer(Modifier.size(8.dp))
                Text(
                    text = detail.take(300),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.size(12.dp))
        }
    }
}

/**
 * Per-step phase for the HUD: past steps are done; the current one is running (or carries
 * the terminal status of the failed/aborted run); the rest are pending.
 */
internal fun stepPhaseFor(run: WorkflowEngine.LiveRun, index: Int): String = when {
    run.status == "success" -> "done"
    run.status == "failed" || run.status == "aborted" ->
        when {
            index < run.currentIndex -> "done"
            index == run.currentIndex -> run.status
            else -> "pending"
        }

    index < run.currentIndex -> "done"
    index == run.currentIndex -> "running"
    else -> "pending"
}

internal fun statusLabelRes(status: String): Int = when (status) {
    "success" -> R.string.operate_done
    "failed" -> R.string.operate_failed
    "aborted" -> R.string.operate_aborted
    else -> R.string.operate_running
}

internal fun stepPhaseLabelRes(phase: String): Int = when (phase) {
    "done" -> R.string.operate_done
    "failed" -> R.string.operate_failed
    "aborted" -> R.string.operate_aborted
    "running" -> R.string.operate_running_short
    else -> R.string.operate_pending
}

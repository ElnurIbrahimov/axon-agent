package me.rerere.rikkahub.workflow.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.workflow.model.WAIT_ACTION_TOOL
import me.rerere.rikkahub.workflow.model.WorkflowAction
import me.rerere.rikkahub.R
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import me.rerere.rikkahub.workflow.model.WorkflowJson
import me.rerere.rikkahub.workflow.record.RecordedWorkflowCompiler
import me.rerere.rikkahub.workflow.record.ScreenRecorder
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton

/**
 * SOTA plan 5.3 - review a recording: the compiled steps, what was skipped, then save as
 * a manual-trigger workflow (runnable from its detail screen / the Operate HUD).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecordWorkflowSheet(
    events: List<ScreenRecorder.RecordedEvent>,
    authoringAssistantId: String?,
    defaultName: String,
    onSave: (WorkflowDefinition) -> Unit,
    onDismiss: () -> Unit,
) {
    val compiled = remember(events, authoringAssistantId) {
        RecordedWorkflowCompiler.compile(events, name = defaultName, authoringAssistantId = authoringAssistantId)
    }
    // The review is editable: reorder steps and insert waits before save.
    var editableActions by remember(compiled) {
        mutableStateOf(compiled.definition?.actions.orEmpty())
    }
    AppBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Text(
                text = stringResource(R.string.record_sheet_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.record_summary, compiled.actionCount, compiled.skipped),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.size(8.dp))
            if (compiled.definition == null) {
                Text(
                    text = stringResource(R.string.record_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    itemsIndexed(editableActions) { idx, action ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = if (action.tool == WAIT_ACTION_TOOL) {
                                    "${idx + 1}. " + stringResource(
                                        R.string.record_step_wait,
                                        action.args["seconds"]?.toString()?.trim('"') ?: "1",
                                    )
                                } else {
                                    "${idx + 1}. ${action.tool} " + action.args.toString().take(60)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            AppQuietButton(onClick = {
                                if (idx > 0) {
                                    editableActions = editableActions.toMutableList().also {
                                        it.add(idx - 1, it.removeAt(idx))
                                    }
                                }
                            }) { Text("\u2191") }
                            AppQuietButton(onClick = {
                                if (idx < editableActions.size - 1) {
                                    editableActions = editableActions.toMutableList().also {
                                        it.add(idx + 1, it.removeAt(idx))
                                    }
                                }
                            }) { Text("\u2193") }
                            AppQuietButton(onClick = {
                                val wait = WorkflowAction(
                                    tool = WAIT_ACTION_TOOL,
                                    args = buildJsonObject { put("seconds", 2f) },
                                    timeoutSeconds = 30,
                                )
                                editableActions = editableActions.toMutableList().also {
                                    it.add(idx + 1, wait)
                                }
                            }) { Text(stringResource(R.string.record_step_insert_wait)) }
                        }
                    }
                }
            }
            Spacer(Modifier.size(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                compiled.definition?.let { definition ->
                    AppPrimaryButton(onClick = { onSave(definition.copy(actions = editableActions)) }) {
                        Text(stringResource(R.string.record_save))
                    }
                }
                AppQuietButton(onClick = onDismiss) {
                    Text(stringResource(R.string.record_discard))
                }
            }
            Spacer(Modifier.size(12.dp))
        }
    }
}

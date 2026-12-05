package me.rerere.rikkahub.ui.components.message

import androidx.compose.material3.LoadingIndicator
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.ai.memory.RecallArm
import me.rerere.rikkahub.data.ai.memory.ScoreBucket
import me.rerere.rikkahub.data.ai.memory.belief.BeliefSource
import me.rerere.rikkahub.data.ai.memory.belief.OwnerEvidence
import me.rerere.rikkahub.data.ai.memory.belief.Provenance
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.koin.compose.koinInject
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppDangerButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton

/**
 * SOTA round - the "N memories used" sheet: resolves the recall annotation's ids to their
 * live rows and offers edit / pin / forget, so memory recall is inspectable and correctable
 * from the chat itself. Rows deleted after the turn simply do not render.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoryRecallSheet(
    ids: List<Int>,
    signalCodes: List<String> = emptyList(),
    onDismiss: () -> Unit,
) {
    val memoryRepository = koinInject<MemoryRepository>()
    val scope = rememberCoroutineScope()
    // Decode the persisted per-row recall signals for the chips.
    val signalById = remember(signalCodes) {
        me.rerere.rikkahub.data.ai.memory.decodeSignals(signalCodes).associateBy { it.id }
    }
    var memories by remember { mutableStateOf<List<AssistantMemory>?>(null) }
    var editing by remember { mutableStateOf<AssistantMemory?>(null) }
    var confirmingForget by remember { mutableStateOf<AssistantMemory?>(null) }

    fun reload() {
        scope.launch {
            memories = runCatching { memoryRepository.getByIds(ids) }.getOrDefault(emptyList())
        }
    }

    LaunchedEffect(ids) { reload() }

    AppBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.memory_recall_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.memory_recall_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            when (val loaded = memories) {
                null -> Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    LoadingIndicator()
                }

                else -> if (loaded.isEmpty()) {
                    Text(
                        text = stringResource(R.string.memory_recall_gone),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(loaded, key = { it.id }) { memory ->
                            MemoryRecallRow(
                                memory = memory,
                                signal = signalById[memory.id],
                                onEdit = { editing = memory },
                                onTogglePin = {
                                    scope.launch {
                                        runCatching {
                                            memoryRepository.setPinned(memory.id, !memory.pinned)
                                        }
                                        reload()
                                    }
                                },
                                onForget = { confirmingForget = memory },
                            )
                        }
                    }
                }
            }
        }
    }

    editing?.let { memory ->
        var text by remember(memory.id) { mutableStateOf(memory.content) }
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { editing = null },
            title = { Text(stringResource(R.string.memory_recall_edit)) },
            text = {
                AppTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                AppPrimaryButton(onClick = {
                    val content = text.trim()
                    editing = null
                    if (content.isNotBlank() && content != memory.content) {
                        scope.launch {
                            // Plan 1.6 - his own correction of a memory the reply used: his text,
                            // with a note of what it replaced.
                            try {
                                memoryRepository.updateContent(
                                    memory.id,
                                    content,
                                    provenance = Provenance(BeliefSource.OWNER),
                                )
                                OwnerEvidence.edited(memoryRepository, memory.id, memory.content)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                android.util.Log.w("MemoryRecallSheet", "memory edit not saved (#${memory.id})", e)
                            }
                            reload()
                        }
                    }
                }) { Text(stringResource(R.string.confirm)) }
            },
            dismissButton = {
                AppQuietButton(onClick = { editing = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    confirmingForget?.let { memory ->
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { confirmingForget = null },
            title = { Text(stringResource(R.string.memory_recall_forget_confirm_title)) },
            text = { Text(stringResource(R.string.memory_recall_forget_confirm_text)) },
            confirmButton = {
                AppDangerButton(onClick = {
                    confirmingForget = null
                    scope.launch {
                        runCatching { memoryRepository.deleteMemory(memory.id) }
                        reload()
                    }
                }) { Text(stringResource(R.string.memory_recall_forget)) }
            },
            dismissButton = {
                AppQuietButton(onClick = { confirmingForget = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun MemoryRecallRow(
    memory: AssistantMemory,
    signal: me.rerere.rikkahub.data.ai.memory.RecallSignalRecord?,
    onEdit: () -> Unit,
    onTogglePin: () -> Unit,
    onForget: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(text = memory.content, style = MaterialTheme.typography.bodyMedium)
        // How this row was recalled (arm + coarse closeness).
        signal?.let { s ->
            Text(
                text = recallSignalLabel(s),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            AppQuietButton(onClick = onEdit) {
                Text(stringResource(R.string.memory_recall_edit))
            }
            AppQuietButton(onClick = onTogglePin) {
                Text(
                    stringResource(
                        if (memory.pinned) R.string.memory_recall_unpin else R.string.memory_recall_pin
                    )
                )
            }
            AppQuietButton(onClick = onForget) {
                Text(stringResource(R.string.memory_recall_forget))
            }
        }
    }
}

/** Shared chip/detail label for one recall signal (both sheets call it). */
@Composable
internal fun recallSignalLabel(signal: me.rerere.rikkahub.data.ai.memory.RecallSignalRecord): String {
    val bucketLabel = when (signal.bucket) {
        ScoreBucket.STRONG -> stringResource(R.string.memory_recall_bucket_strong)
        ScoreBucket.CLOSE -> stringResource(R.string.memory_recall_bucket_close)
        ScoreBucket.WEAK -> stringResource(R.string.memory_recall_bucket_weak)
        ScoreBucket.NONE -> null
    }
    return when (signal.arm) {
        RecallArm.SIMILARITY -> listOfNotNull(
            stringResource(R.string.memory_recall_arm_similarity),
            bucketLabel,
        ).joinToString(" \u00b7 ")
        RecallArm.KEYWORD -> stringResource(R.string.memory_recall_arm_keyword)
        RecallArm.EARLIER_MESSAGE -> stringResource(R.string.memory_recall_arm_earlier)
        RecallArm.ENTITY -> stringResource(R.string.memory_recall_arm_entity, signal.detail)
        RecallArm.PINNED -> stringResource(R.string.memory_recall_arm_pinned)
        RecallArm.RECENT -> stringResource(R.string.memory_recall_arm_recent)
    }
}

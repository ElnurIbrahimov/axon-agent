package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.metadata.resolveContextLength
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.ui.pages.chat.ContextUsage
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet

/**
 * SOTA round C - the per-turn "why this answer" sheet: model / timing / tokens / cost /
 * tools / memory / plan / reflection / stop reason, assembled from the message's own
 * persisted data. Rows without data are omitted; nothing here is invented.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MessageTraceSheet(
    message: UIMessage,
    settings: Settings,
    onDismissRequest: () -> Unit,
) {
    val trace = remember(message, settings) {
        val model = settings.findModelById(message.modelId)
        MessageTrace.build(
            message = message,
            model = model,
            providerLabel = model?.findProvider(settings.providers, checkOverwrite = false)?.name,
            contextWindow = model?.let { settings.resolveContextLength(it) },
        )
    }
    AppBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.chat_trace_title),
                style = MaterialTheme.typography.titleMedium,
            )
            TraceRow(
                label = stringResource(R.string.chat_trace_model),
                value = listOfNotNull(trace.modelLabel, trace.providerLabel)
                    .joinToString(" · ")
                    .ifBlank { null },
            )
            TraceRow(
                label = stringResource(R.string.chat_trace_duration),
                value = trace.durationMs?.let { MessageTrace.formatDuration(it) },
            )
            TraceRow(
                label = stringResource(R.string.chat_trace_tokens),
                value = tokensValue(trace),
            )
            // E7 - where a turn paid full price: the steps that re-read most of their prompt.
            TraceRow(
                label = stringResource(R.string.chat_trace_cache_misses),
                value = cacheMissesValue(message),
            )
            TraceRow(
                label = stringResource(R.string.chat_trace_context),
                value = trace.contextPercent?.let { "$it%" },
            )
            TraceRow(
                label = stringResource(R.string.chat_trace_cost),
                value = trace.costUsd?.let { cost ->
                    (if (trace.costIsEstimate) "≈ " else "") + MessageTrace.formatCost(cost)
                },
            )
            TraceRow(
                label = stringResource(R.string.chat_trace_tools),
                value = toolsValue(trace),
            )
            TraceRow(
                label = stringResource(R.string.chat_trace_memory),
                value = trace.memoryCount?.let { androidx.compose.ui.res.pluralStringResource(R.plurals.memory_recall_used, it, it) },
            )
            // The ranked recall detail: which arm carried each row.
            if (trace.memorySignals.isNotEmpty()) {
                val records = me.rerere.rikkahub.data.ai.memory.decodeSignals(trace.memorySignals)
                Text(
                    text = stringResource(R.string.chat_trace_memory_detail),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                records.take(12).forEach { record ->
                    Text(
                        text = "\u00b7 ${recallSignalLabel(record)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            TraceRow(
                label = stringResource(R.string.chat_trace_plan),
                value = trace.planSteps?.let {
                    pluralStringResource(R.plurals.chat_message_plan_header, it, it)
                },
            )
            TraceRow(
                label = stringResource(R.string.chat_trace_reflection),
                value = trace.reflectionGaveUp?.let { gaveUp ->
                    stringResource(
                        if (gaveUp) R.string.chat_message_reflection_gave_up
                        else R.string.chat_message_reflection_retry
                    )
                },
            )
            TraceRow(
                label = stringResource(R.string.chat_trace_stop_reason),
                value = trace.stopReason?.let { stringResource(stopReasonLabelRes(it)) },
            )
        }
    }
}

@Composable
private fun TraceRow(label: String, value: String?) {
    if (value.isNullOrBlank()) return
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(96.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun tokensValue(trace: MessageTraceData): String? {
    val promptLabel = stringResource(R.string.chat_trace_tokens_prompt)
    val cachedLabel = stringResource(R.string.chat_trace_tokens_cached)
    val completionLabel = stringResource(R.string.chat_trace_tokens_completion)
    val totalLabel = stringResource(R.string.chat_trace_tokens_total)
    val reasoningLabel = stringResource(R.string.chat_trace_tokens_reasoning)
    val parts = mutableListOf<String>()
    trace.promptTokens?.let { prompt ->
        val cached = trace.cachedTokens?.let { " ($cachedLabel ${ContextUsage.formatTokens(it)})" }.orEmpty()
        parts += "$promptLabel ${ContextUsage.formatTokens(prompt)}$cached"
    }
    trace.completionTokens?.let { completion ->
        val thinking = trace.reasoningTokens?.let { " ($reasoningLabel ${ContextUsage.formatTokens(it)})" }.orEmpty()
        parts += "$completionLabel ${ContextUsage.formatTokens(completion)}$thinking"
    }
    trace.totalTokens?.let { parts += "$totalLabel ${ContextUsage.formatTokens(it)}" }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

@Composable
private fun cacheMissesValue(message: UIMessage): String? {
    val misses = message.stepUsages.withIndex().filter { it.value.miss != null }
    if (misses.isEmpty()) return null
    val reasons = mapOf(
        "tools" to stringResource(R.string.chat_trace_miss_tools),
        "compaction" to stringResource(R.string.chat_trace_miss_compaction),
        "idle" to stringResource(R.string.chat_trace_miss_idle),
        "unknown" to stringResource(R.string.chat_trace_miss_unknown),
    )
    // A loop, not joinToString's lambda: stringResource needs the composable scope.
    val lines = mutableListOf<String>()
    for ((index, step) in misses) {
        lines += stringResource(
            R.string.chat_trace_miss_line,
            index + 1,
            ContextUsage.formatTokens(step.prompt - step.cached),
            reasons[step.miss] ?: step.miss.orEmpty(),
        )
    }
    return lines.joinToString(SEPARATOR_NEWLINE)
}

@Composable
private fun toolsValue(trace: MessageTraceData): String? {
    if (trace.toolEntries.isEmpty()) return null
    val summary = MessageTrace.toolSummary(trace.toolEntries)
    return if (trace.deniedCount > 0) {
        summary + " · " + pluralStringResource(R.plurals.chat_trace_tools_denied, trace.deniedCount, trace.deniedCount)
    } else {
        summary
    }
}

private const val SEPARATOR_NEWLINE = "\n"

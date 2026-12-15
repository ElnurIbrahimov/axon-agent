package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.memory.MemoryReceipts
import me.rerere.rikkahub.data.ai.memory.NotedMemory
import me.rerere.rikkahub.data.ai.memory.editNoted
import me.rerere.rikkahub.data.ai.memory.ideas.ReinventionNote
import me.rerere.rikkahub.data.ai.memory.undoNoted
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppTextField
import me.rerere.rikkahub.ui.theme.appSurfaces
import org.koin.compose.koinInject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Memory plan 3.4 - "You proposed this on 3 Oct in "Lighthouse"; parked because Y." as a string
 * resource and its arguments: the chat and the reason only when known.
 */
internal fun reinventionReceipt(
    note: ReinventionNote,
    locale: Locale = Locale.getDefault(),
    zone: ZoneId = ZoneId.systemDefault(),
): Pair<Int, Array<Any>> {
    val day = DateTimeFormatter.ofPattern("d MMM", locale).format(Instant.ofEpochMilli(note.proposedAtMs).atZone(zone))
    val title = note.chatTitle
    val why = note.parkedBecause?.trim()?.trimEnd('.', '!', ';')?.takeIf { it.isNotEmpty() }
    return when {
        title != null && why != null -> R.string.memory_noted_reinvented_chat_parked to arrayOf<Any>(day, title, why)
        title != null -> R.string.memory_noted_reinvented_chat to arrayOf<Any>(day, title)
        why != null -> R.string.memory_noted_reinvented_parked to arrayOf<Any>(day, why)
        else -> R.string.memory_noted_reinvented to arrayOf<Any>(day)
    }
}

/**
 * M7a - "Noted: moved to Munich · Undo · Edit" under the reply whose extraction saved or changed a
 * memory. Shown only while the receipt is fresh in this process; the memory page stays the record.
 */
@Composable
fun NotedReceipt(messageId: String, modifier: Modifier = Modifier) {
    val noted by remember(messageId) { MemoryReceipts.observe(messageId) }
        .collectAsState(initial = MemoryReceipts.current(messageId))
    val items = noted?.takeIf { it.isNotEmpty() } ?: return
    val repo: MemoryRepository = koinInject()
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<NotedMemory?>(null) }
    val first = items.first()
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(if (first.updated) R.string.memory_noted_updated else R.string.memory_noted, first.content) +
                    if (items.size > 1) " " + stringResource(R.string.memory_noted_more, items.size - 1) else "",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            // Memory plan 3.4 - an idea he had before: when, where, and why it was parked.
            items.firstNotNullOfOrNull { it.reinvention }?.let { note ->
                val (res, args) = reinventionReceipt(note)
                Text(
                    text = stringResource(res, *args),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        AppQuietButton(onClick = {
            scope.launch {
                items.forEach { item ->
                    runCatching { undoNoted(repo, item) }
                        .onFailure { android.util.Log.w("NotedReceipt", "undo failed for #${item.id}", it) }
                }
                MemoryReceipts.dismiss(messageId)
            }
        }) { Text(stringResource(R.string.memory_noted_undo)) }
        AppQuietButton(onClick = { editing = first }) { Text(stringResource(R.string.edit)) }
    }
    editing?.let { item ->
        var text by remember(item.id) { mutableStateOf(item.content) }
        AlertDialog(
            onDismissRequest = { editing = null },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            title = { Text(stringResource(R.string.edit)) },
            text = { AppTextField(value = text, onValueChange = { text = it }, modifier = Modifier.fillMaxWidth()) },
            confirmButton = {
                AppPrimaryButton(
                    onClick = {
                        val saved = text.trim()
                        scope.launch {
                            runCatching { editNoted(repo, item, saved) }
                                .onFailure { android.util.Log.w("NotedReceipt", "edit failed for #${item.id}", it) }
                            MemoryReceipts.dismiss(messageId)
                        }
                        editing = null
                    },
                    enabled = text.isNotBlank() && text.trim() != item.content.trim(),
                ) { Text(stringResource(R.string.save)) }
            },
            dismissButton = { AppQuietButton(onClick = { editing = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

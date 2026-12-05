package me.rerere.rikkahub.ui.components.ai

import android.os.SystemClock
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Timer02
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.cost.conversationCost
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.chat.LongTaskBudget
import me.rerere.rikkahub.ui.components.ui.AppFilterChip
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.appSurfaces
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

/** The budgets offered: minutes of work, and spend caps in dollars (null = no cap). */
internal val LONG_TASK_MINUTES = listOf(30, 60, 120, 240)
internal val LONG_TASK_CAPS = listOf<Double?>(null, 1.0, 3.0, 10.0)

/** "45 min" or "2 h 10 min". */
@Composable
internal fun longTaskDuration(ms: Long): String {
    val minutes = (ms / 60_000L).toInt()
    val hours = minutes / 60
    val rest = minutes % 60
    return when {
        hours == 0 -> stringResource(R.string.long_task_minutes, rest.toString())
        rest == 0 -> stringResource(R.string.long_task_hours, hours.toString())
        else -> stringResource(R.string.long_task_hours, hours.toString()) + " " +
            stringResource(R.string.long_task_minutes, rest.toString())
    }
}

internal fun usdLabel(usd: Double): String =
    "$" + java.math.BigDecimal(usd).setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()

/** The + sheet row: start long-task mode for this chat, or end it. */
@Composable
internal fun LongTaskRow(conversationId: Uuid) {
    val chatService = koinInject<ChatService>()
    val tasks by chatService.longTasks.collectAsStateWithLifecycle()
    val active = tasks[conversationId]
    var showDialog by remember { mutableStateOf(false) }
    val tint = if (active != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
    ListItem(
        leadingContent = { PlusSheetIcon(HugeIcons.Timer02, tint = tint) },
        headlineContent = { Text(stringResource(R.string.long_task_title), color = tint) },
        supportingContent = {
            Text(
                text = if (active != null) {
                    stringResource(R.string.long_task_on_desc, longTaskDuration(active.remainingMs(SystemClock.elapsedRealtime())))
                } else {
                    stringResource(R.string.long_task_off_desc)
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .clip(MaterialTheme.shapes.large)
            .clickable { if (active != null) chatService.endLongTask(conversationId) else showDialog = true },
    )
    if (showDialog) {
        LongTaskDialog(
            onDismiss = { showDialog = false },
            onStart = { minutes, cap ->
                chatService.startLongTask(conversationId, minutes, cap)
                showDialog = false
            },
        )
    }
}

@Composable
private fun LongTaskDialog(onDismiss: () -> Unit, onStart: (Int, Double?) -> Unit) {
    var minutes by remember { mutableIntStateOf(60) }
    var cap by remember { mutableStateOf<Double?>(3.0) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.appSurfaces.card,
        tonalElevation = 0.dp,
        title = { Text(stringResource(R.string.long_task_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.long_task_dialog_text), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.long_task_time), style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LONG_TASK_MINUTES.forEach { option ->
                        AppFilterChip(
                            selected = minutes == option,
                            onClick = { minutes = option },
                            label = { Text(longTaskDuration(option * 60_000L)) },
                        )
                    }
                }
                Text(stringResource(R.string.long_task_cap), style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LONG_TASK_CAPS.forEach { option ->
                        AppFilterChip(
                            selected = cap == option,
                            onClick = { cap = option },
                            label = { Text(option?.let(::usdLabel) ?: stringResource(R.string.long_task_no_cap)) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            AppPrimaryButton(onClick = { onStart(minutes, cap) }) { Text(stringResource(R.string.long_task_start)) }
        },
        dismissButton = {
            AppQuietButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/** The bar above the composer while the chat is in long-task mode: time left, spend, End. */
@Composable
internal fun LongTaskBar(conversation: Conversation) {
    val chatService = koinInject<ChatService>()
    val tasks by chatService.longTasks.collectAsStateWithLifecycle()
    val budget = tasks[conversation.id] ?: return
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(budget) {
        while (true) {
            now = SystemClock.elapsedRealtime()
            delay(15_000L)
        }
    }
    val settings = LocalSettings.current
    val spent = remember(conversation.messageNodes, settings, budget) {
        conversationCost(conversation.messageNodes.flatMap { it.messages }) { id -> settings.findModelById(id) }
            ?.let { (it.usd - budget.costAtStartUsd).coerceAtLeast(0.0) }
    }
    if (budget.remainingMs(now) <= 0L) {
        // The time ran out while the chat sat idle: nothing more will run under it. A round
        // still running reports the end itself.
        LaunchedEffect(budget, now) {
            if (conversation.id !in chatService.generatingConversationIds()) chatService.endLongTask(conversation.id)
        }
        return
    }
    LongTaskBarContent(budget, now, spent, onEnd = { chatService.endLongTask(conversation.id) })
}

@Composable
private fun LongTaskBarContent(budget: LongTaskBudget, nowElapsedMs: Long, spentUsd: Double?, onEnd: () -> Unit) {
    val spentText = spentUsd?.let { usd ->
        budget.capUsd?.let { stringResource(R.string.long_task_spent_of, usdLabel(usd), usdLabel(it)) } ?: usdLabel(usd)
    }
    Surface(
        color = MaterialTheme.appSurfaces.card,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Row(modifier = Modifier.padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                HugeIcons.Timer02,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(end = 8.dp),
            )
            Text(
                text = listOfNotNull(
                    stringResource(R.string.long_task_bar, longTaskDuration(budget.remainingMs(nowElapsedMs))),
                    spentText,
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            AppQuietButton(onClick = onEnd, accent = true) { Text(stringResource(R.string.long_task_end)) }
        }
    }
}

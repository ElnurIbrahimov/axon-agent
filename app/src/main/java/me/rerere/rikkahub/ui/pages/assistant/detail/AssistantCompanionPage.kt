package me.rerere.rikkahub.ui.pages.assistant.detail

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Eraser
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.companion.CompanionPreferences
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import me.rerere.rikkahub.ui.components.ui.Tag
import me.rerere.rikkahub.utils.plus
import org.koin.compose.koinInject

/**
 * F11 Companionship — the assistant's shared-history section: days together, exchanged
 * messages, conversation count, earned milestones, and a reset action. Read-only over
 * [CompanionPreferences]; the recording happens in ChatService after each interactive turn.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AssistantCompanionPage(id: String) {
    val companion: CompanionPreferences = koinInject()
    val record by androidx.compose.runtime.remember(companion, id) { companion.recordFlow(id) }.collectAsStateWithLifecycle(initialValue = null)
    val scope = rememberCoroutineScope()
    var showReset by remember { mutableStateOf(false) }
    // One snapshot for the day labels — they only change across midnight.
    val nowMs = remember { System.currentTimeMillis() }

    AppConfirmDialog(
        show = showReset,
        title = stringResource(R.string.companion_reset_confirm_title),
        confirmText = stringResource(R.string.companion_reset_action),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            scope.launch {
                companion.clear(id)
            }
            showReset = false
        },
        onDismiss = { showReset = false },
        destructive = true,
        text = { Text(stringResource(R.string.companion_reset_confirm_body)) },
    )

    AppPage(title = stringResource(R.string.assistant_page_tab_companion)) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                AppCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        val current = record
                        if (current == null || current.turns <= 0) {
                            Text(
                                text = stringResource(R.string.companion_no_record),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            val days = ((nowMs - current.firstChatAtMs) / (24L * 60 * 60 * 1000))
                                .coerceAtLeast(0)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Stat(stringResource(R.string.companion_days_label), days.toString())
                                Stat(stringResource(R.string.companion_turns_label), current.turns.toString())
                                Stat(
                                    stringResource(R.string.companion_conversations_label),
                                    current.conversations.toString(),
                                )
                            }
                            val milestones = current.milestones.keys.sorted()
                            if (milestones.isNotEmpty()) {
                                Text(
                                    text = stringResource(R.string.companion_milestones_label),
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    milestones.forEach { milestone ->
                                        Tag { Text(milestoneLabel(milestone)) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            item {
                AppCardGroup {
                    row(
                        title = R.string.companion_reset,
                        subtitle = R.string.companion_reset_desc,
                        icon = HugeIcons.Eraser,
                        onClick = { showReset = true },
                        destructive = true,
                    )
                }
            }
        }
    }
}

@Composable
private fun Stat(label: String, value: String) {
    Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
        Text(text = value, style = MaterialTheme.typography.headlineSmall)
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun milestoneLabel(milestone: String): String = stringResource(
    when (milestone) {
        "turns_100" -> R.string.companion_milestone_turns_100
        "turns_1000" -> R.string.companion_milestone_turns_1000
        "days_30" -> R.string.companion_milestone_days_30
        "days_100" -> R.string.companion_milestone_days_100
        "days_365" -> R.string.companion_milestone_days_365
        else -> R.string.companion_milestones_label
    },
)

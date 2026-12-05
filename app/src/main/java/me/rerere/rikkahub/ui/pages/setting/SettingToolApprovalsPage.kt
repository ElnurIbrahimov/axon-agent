package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.preferences.ApprovalStatsState
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.data.preferences.ToolApprovalStatsStore
import me.rerere.rikkahub.data.preferences.suggestionsFor
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.plus
import org.koin.compose.koinInject
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.Switch

/**
 * Lists every tool the user has granted "Always Allow" to (across the whole app, persistent
 * to disk) and lets them revoke individual entries or all of them at once.
 *
 * Also surfaces the "I AM STUPID" YOLO toggle: when enabled, every tool call auto-approves
 * across every conversation and every surface. HARDLINE patterns (rm -rf /, mkfs, …) still
 * block; nothing else does. Behind a confirm dialog because flipping it on is a live
 * foot-gun and the user should own the choice deliberately.
 *
 * "Allow for this chat" grants are NOT shown here — they live in process memory only and
 * vanish on /new or app restart. There's no useful surface for them in Settings.
 */
@Composable
fun SettingToolApprovalsPage() {
    val prefs: ToolApprovalPreferences = koinInject()
    val stats: ToolApprovalStatsStore = koinInject()
    val granted by prefs.alwaysAllowFlow.collectAsStateWithLifecycle(initialValue = emptySet())
    val statsState by stats.stateFlow.collectAsStateWithLifecycle(initialValue = ApprovalStatsState())
    // Brief round — learned suggestions: tools the user keeps approving but never sees
    // offered a shortcut for. Computed from the tallies + the current grant set; nothing
    // here is persisted as a suggestion.
    val suggestions = remember(statsState, granted) {
        suggestionsFor(statsState, granted, System.currentTimeMillis())
    }
    val yolo by prefs.globalYoloFlow.collectAsStateWithLifecycle(initialValue = false)
    val scope = rememberCoroutineScope()

    var pendingYoloEnable by remember { mutableStateOf(false) }
    // The confirm reads red: YOLO skips every approval.
    AppConfirmDialog(
        show = pendingYoloEnable,
        title = stringResource(R.string.setting_page_tool_approvals_yolo_dialog_title),
        confirmText = stringResource(R.string.setting_page_tool_approvals_yolo_dialog_confirm),
        dismissText = stringResource(R.string.setting_page_tool_approvals_yolo_dialog_cancel),
        onConfirm = {
            pendingYoloEnable = false
            scope.launch { prefs.setYolo(true) }
        },
        onDismiss = { pendingYoloEnable = false },
        destructive = true,
        text = { Text(stringResource(R.string.setting_page_tool_approvals_yolo_dialog_body)) },
    )

    AppPage(title = stringResource(R.string.setting_page_tool_approvals)) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // YOLO toggle. Top of the page so the user always sees its state when they
            // come here. Background goes red when the toggle is on so it's visually
            // unmistakable that approvals are off.
            item {
                val containerColor =
                    if (yolo) MaterialTheme.colorScheme.errorContainer
                    else MaterialTheme.appSurfaces.card
                val onContainer =
                    if (yolo) MaterialTheme.colorScheme.onErrorContainer
                    else MaterialTheme.colorScheme.onSurfaceVariant
                AppCard(
                    modifier = Modifier.fillMaxWidth(),
                    color = containerColor,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.setting_page_tool_approvals_yolo_title),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = onContainer,
                            )
                            Text(
                                text = stringResource(
                                    if (yolo) R.string.setting_page_tool_approvals_yolo_on
                                    else R.string.setting_page_tool_approvals_yolo_off
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = onContainer,
                            )
                        }
                        Switch(
                            checked = yolo,
                            onCheckedChange = { wantOn ->
                                if (wantOn) {
                                    pendingYoloEnable = true
                                } else {
                                    scope.launch { prefs.setYolo(false) }
                                }
                            },
                            // On reads red: YOLO skips every approval.
                            trackColor = MaterialTheme.colorScheme.error,
                            thumbColor = MaterialTheme.colorScheme.onError,
                        )
                    }
                }
            }

            item {
                Text(
                    text = stringResource(R.string.setting_page_tool_approvals_header),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            if (suggestions.isNotEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.setting_page_tool_approvals_suggestions_header),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
                item {
                    AppCardGroup(modifier = Modifier.fillMaxWidth()) {
                        suggestions.forEach { entry ->
                            item(
                                headlineContent = { Text(entry.tool) },
                                supportingContent = {
                                    val approvals = entry.approvedOnce + entry.approvedChat
                                    Text(
                                        pluralStringResource(
                                            R.plurals.setting_page_tool_approvals_suggest_body,
                                            approvals,
                                            approvals,
                                        )
                                    )
                                },
                                trailingContent = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        AppQuietButton(
                                            onClick = {
                                                scope.launch {
                                                    prefs.grantAlways(entry.tool)
                                                    stats.clear(entry.tool)
                                                }
                                            },
                                            accent = true,
                                        ) {
                                            Text(stringResource(R.string.setting_page_tool_approvals_suggest_allow))
                                        }
                                        IconButton(onClick = {
                                            scope.launch { stats.dismiss(entry.tool) }
                                        }) {
                                            Icon(
                                                imageVector = HugeIcons.Cancel01,
                                                contentDescription = stringResource(
                                                    R.string.setting_page_tool_approvals_suggest_dismiss
                                                ),
                                            )
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
            if (granted.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.setting_page_tool_approvals_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            } else {
                item {
                    AppCardGroup(modifier = Modifier.fillMaxWidth()) {
                        granted.sorted().forEach { toolName ->
                            item(
                                headlineContent = { Text(me.rerere.rikkahub.ui.components.message.tools.humanToolName(toolName)) },
                                supportingContent = { Text(toolName) },
                                trailingContent = {
                                    IconButton(onClick = {
                                        scope.launch { prefs.revoke(toolName) }
                                    }) {
                                        Icon(
                                            imageVector = HugeIcons.Cancel01,
                                            contentDescription = stringResource(
                                                R.string.setting_page_tool_approvals_revoke
                                            ),
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
                item {
                    AppQuietButton(onClick = { scope.launch { prefs.revokeAll() } }) {
                        Text(stringResource(R.string.setting_page_tool_approvals_revoke_all))
                    }
                }
            }
        }
    }
}

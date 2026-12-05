package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.codex.CodexAccount
import me.rerere.rikkahub.ui.pages.setting.components.CodexUsageRow
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton

/**
 * Codex plan-quota sheet opened from the chat header chip: per-account windows (5h / weekly)
 * with remaining percent, reset times, and a manual refresh. The data comes from the account
 * repository (rate-limit headers keep it fresh during use; refresh re-fetches explicitly).
 */
@Composable
internal fun CodexUsageSheet(
    accounts: List<CodexAccount>,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    AppBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.codex_usage_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                AppSecondaryButton(
                    onClick = onRefresh,
                    // The handler refreshes only ENABLED
                    // accounts; enabling the button on any account made it an
                    // enabled-looking no-op when every account was disabled.
                    enabled = accounts.any { it.enabled },
                ) {
                    Text(stringResource(R.string.codex_check_status))
                }
            }

            val visibleAccounts = accounts.filter { it.enabled }.ifEmpty { accounts }
            if (visibleAccounts.none { it.usage != null }) {
                Text(
                    text = stringResource(R.string.codex_usage_none),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                visibleAccounts.forEach { account ->
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column {
                            Text(account.name, style = MaterialTheme.typography.titleSmall)
                            if (account.email.isNotBlank()) {
                                Text(
                                    text = account.email,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        account.usage?.primary?.let { window ->
                            CodexUsageRow(
                                window = window,
                                fallbackName = stringResource(R.string.codex_five_hour_limit),
                            )
                        }
                        account.usage?.secondary?.let { window ->
                            CodexUsageRow(
                                window = window,
                                fallbackName = stringResource(R.string.codex_weekly_limit),
                            )
                        }
                        account.usage?.let { usage ->
                            Text(
                                text = stringResource(
                                    R.string.codex_usage_updated_at,
                                    USAGE_UPDATED_FORMAT.format(Instant.ofEpochMilli(usage.updatedAt)),
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

private val USAGE_UPDATED_FORMAT: DateTimeFormatter = DateTimeFormatter
    .ofPattern("yyyy-MM-dd HH:mm")
    .withZone(ZoneId.systemDefault())

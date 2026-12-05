package me.rerere.rikkahub.ui.pages.setting.scheduledjobs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel

/** Settings › Privacy & safety › Pinned approvals: every pin on every job, each revocable, and "Revoke all". */
@Composable
fun SettingPinnedApprovalsPage(vm: PinnedApprovalsVM = koinViewModel()) {
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<PinListItem>>(emptyList()) }
    var confirmAll by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { items = vm.loadAll() }

    AppConfirmDialog(
        show = confirmAll,
        title = stringResource(R.string.pins_revoke_all_title),
        confirmText = stringResource(R.string.pins_revoke_all),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            confirmAll = false
            scope.launch {
                vm.revokeAll()
                items = vm.loadAll()
            }
        },
        onDismiss = { confirmAll = false },
        destructive = true,
    ) {
        Text(stringResource(R.string.pins_revoke_all_body))
    }

    AppPage(title = stringResource(R.string.pins_page_title)) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Text(
                    stringResource(R.string.pins_page_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (items.isEmpty()) {
                item { Text(stringResource(R.string.pins_page_empty)) }
            }
            items(items, key = { it.pin.id }) { item ->
                PinnedGrantRow(item.pin, item.jobName) {
                    scope.launch {
                        vm.revokeRow(item)
                        items = vm.loadAll()
                    }
                }
            }
            if (items.isNotEmpty()) {
                item {
                    AppQuietButton(onClick = { confirmAll = true }) {
                        Text(stringResource(R.string.pins_revoke_all), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

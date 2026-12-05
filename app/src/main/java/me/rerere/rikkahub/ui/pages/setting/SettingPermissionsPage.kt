package me.rerere.rikkahub.ui.pages.setting

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.permissions.PermissionInventory
import me.rerere.rikkahub.data.permissions.PermissionInventory.GrantAction
import me.rerere.rikkahub.data.permissions.PermissionInventory.Group
import me.rerere.rikkahub.data.permissions.PermissionInventory.Status
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * Auto-discovered permission overview. Reads every <uses-permission> the app declares plus
 * two virtual rows for the AccessibilityService / NotificationListener bindings, classifies
 * them by how the user grants each, and surfaces a tap-to-grant button per row.
 *
 * Future-proof: when a new <uses-permission> is added to the manifest it shows up here
 * automatically. The friendly-label map covers our currently-used dangerous perms; unmapped
 * ones fall back to a humanized constant name.
 */
@Composable
fun SettingPermissionsPage() {
    val context = LocalContext.current

    var rows by remember { mutableStateOf(PermissionInventory.build(context)) }

    val refreshNow = {
        rows = PermissionInventory.build(context)
    }

    val runtimeRequester = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        refreshNow()
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshNow()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val grouped = rows.groupBy { it.group }

    AppPage(title = stringResource(R.string.setting_page_permissions)) { padding ->
        // The padding sits inside the scroll, so the content scrolls under the bars.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Group.values().forEach { group ->
                val rowsForGroup = grouped[group] ?: return@forEach
                if (rowsForGroup.isEmpty()) return@forEach
                AppCardGroup(title = sectionTitle(group)) {
                    rowsForGroup.forEach { row ->
                        val grantAction = row.grant
                        val click: (() -> Unit)? = when {
                            grantAction is GrantAction.Runtime
                                && row.status != Status.GRANTED -> {
                                { runtimeRequester.launch(grantAction.permission) }
                            }
                            grantAction is GrantAction.SystemSettings -> {
                                { context.startActivity(grantAction.intent) }
                            }
                            else -> null
                        }
                        item(
                            onClick = click,
                            headlineContent = { Text(row.label) },
                            supportingContent = { Text(row.description) },
                            trailingContent = {
                                val statusText = when (row.status) {
                                    Status.GRANTED -> stringResource(R.string.setting_page_permissions_status_granted)
                                    Status.AUTO_GRANTED -> stringResource(R.string.setting_page_permissions_status_auto_granted)
                                    Status.DENIED -> stringResource(R.string.setting_page_permissions_status_denied)
                                }
                                // Green, not primary: in Clay, primary and error are both terracotta-red.
                                val tint = when (row.status) {
                                    Status.GRANTED -> MaterialTheme.appSurfaces.success
                                    Status.AUTO_GRANTED -> MaterialTheme.colorScheme.onSurfaceVariant
                                    Status.DENIED -> MaterialTheme.colorScheme.error
                                }
                                Text(
                                    text = statusText,
                                    color = tint,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun sectionTitle(group: Group): String = when (group) {
    Group.ServicesAndIntegrations ->
        stringResource(R.string.setting_page_permissions_group_services)
    Group.SpecialAccess ->
        stringResource(R.string.setting_page_permissions_group_special)
    Group.Runtime ->
        stringResource(R.string.setting_page_permissions_group_runtime)
    Group.AutoGranted ->
        stringResource(R.string.setting_page_permissions_group_auto)
}

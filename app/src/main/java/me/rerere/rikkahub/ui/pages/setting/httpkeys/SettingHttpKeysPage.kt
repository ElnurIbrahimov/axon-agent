package me.rerere.rikkahub.ui.pages.setting.httpkeys

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.secure.HttpKeyInfo
import me.rerere.rikkahub.data.datastore.secure.HttpKeySaveResult
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import me.rerere.rikkahub.ui.components.ui.AppFab
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppTextField
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.appSurfaces
import org.koin.androidx.compose.koinViewModel

/**
 * Settings › Connections › Keys. He adds an API key and the hosts it may go to; the assistant
 * writes `{{key:NAME}}` and the phone fills the value in when the request runs. The value is
 * never shown back.
 */
@Composable
fun SettingHttpKeysPage(vm: HttpKeysVM = koinViewModel()) {
    val keys by vm.keys.collectAsStateWithLifecycle()
    val toaster = LocalToaster.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<HttpKeyInfo?>(null) }
    var deleteTarget by remember { mutableStateOf<HttpKeyInfo?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }

    AppPage(
        title = stringResource(R.string.setting_page_http_keys),
        floatingActionButton = {
            AppFab(
                onClick = { adding = true },
                icon = HugeIcons.Add01,
                contentDescription = stringResource(R.string.http_keys_add),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.http_keys_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            if (keys.isEmpty()) {
                Text(
                    stringResource(R.string.http_keys_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp),
                )
            } else {
                val deleteLabel = stringResource(R.string.delete)
                AppCardGroup {
                    keys.forEach { key ->
                        item(
                            onClick = { editing = key },
                            headlineContent = { Text(key.name, fontFamily = FontFamily.Monospace) },
                            supportingContent = { Text(key.hosts.joinToString(", ")) },
                            trailingContent = {
                                IconButton(onClick = { deleteTarget = key }) {
                                    Icon(HugeIcons.Delete01, contentDescription = deleteLabel)
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    if (adding || editing != null) {
        HttpKeyEditor(
            existing = editing,
            error = saveError,
            onDismiss = {
                adding = false
                editing = null
                saveError = null
            },
            onSave = { name, value, hosts ->
                scope.launch {
                    val result = vm.save(name, value, hosts, editing = editing != null)
                    if (result == HttpKeySaveResult.SAVED) {
                        adding = false
                        editing = null
                        saveError = null
                        toaster.show(resources.getString(R.string.http_keys_saved), type = ToastType.Success)
                    } else {
                        val broad = vm.broadWildcardIn(hosts)
                        // Shown in the dialog: a toast sits behind it, hidden by the keyboard.
                        saveError = if (result == HttpKeySaveResult.BROAD_WILDCARD && broad != null) {
                            resources.getString(R.string.http_keys_error_broad_wildcard, broad)
                        } else {
                            resources.getString(result.messageRes())
                        }
                    }
                }
            },
        )
    }

    AppConfirmDialog(
        show = deleteTarget != null,
        title = stringResource(R.string.http_keys_delete_title, deleteTarget?.name.orEmpty()),
        confirmText = stringResource(R.string.delete),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            deleteTarget?.let { target -> scope.launch { vm.delete(target.name) } }
            deleteTarget = null
        },
        onDismiss = { deleteTarget = null },
        destructive = true,
    ) {
        Text(stringResource(R.string.http_keys_delete_body, deleteTarget?.name.orEmpty()))
    }
}

private fun HttpKeySaveResult.messageRes(): Int = when (this) {
    HttpKeySaveResult.SAVED -> R.string.http_keys_saved
    HttpKeySaveResult.BAD_NAME -> R.string.http_keys_error_name
    HttpKeySaveResult.NAME_TAKEN -> R.string.http_keys_error_name_taken
    HttpKeySaveResult.BAD_HOSTS, HttpKeySaveResult.BROAD_WILDCARD -> R.string.http_keys_error_hosts
    HttpKeySaveResult.BAD_VALUE -> R.string.http_keys_error_value
    HttpKeySaveResult.STORE_UNAVAILABLE -> R.string.http_keys_error_store
}

@Composable
private fun HttpKeyEditor(
    existing: HttpKeyInfo?,
    error: String?,
    onDismiss: () -> Unit,
    onSave: (name: String, value: String, hosts: String) -> Unit,
) {
    // Plain remember, not rememberSaveable: the typed value must not land in the saved-state bundle.
    var name by remember(existing) { mutableStateOf(existing?.name.orEmpty()) }
    var value by remember(existing) { mutableStateOf("") }
    var hosts by remember(existing) { mutableStateOf(existing?.hosts?.joinToString("\n").orEmpty()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            // The error sits under the title, outside the scrolling fields, so it stays in view.
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(if (existing == null) R.string.http_keys_add_title else R.string.http_keys_edit_title))
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AppTextField(
                    value = name,
                    // The name is what the chat writes: lower case, digits and _ only.
                    onValueChange = { typed ->
                        name = typed.lowercase().filter { it in 'a'..'z' || it in '0'..'9' || it == '_' }.take(32)
                    },
                    enabled = existing == null,
                    labelText = stringResource(R.string.http_keys_field_name),
                    supportingText = { Text(stringResource(R.string.http_keys_field_name_hint)) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth(),
                )
                AppTextField(
                    value = value,
                    onValueChange = { value = it },
                    labelText = stringResource(R.string.http_keys_field_value),
                    supportingText = existing?.let { { Text(stringResource(R.string.http_keys_value_keep_hint)) } },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )
                AppTextField(
                    value = hosts,
                    onValueChange = { hosts = it },
                    labelText = stringResource(R.string.http_keys_field_hosts),
                    supportingText = { Text(stringResource(R.string.http_keys_field_hosts_hint)) },
                    minLines = 2,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            AppPrimaryButton(onClick = { onSave(name, value, hosts) }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = {
            AppQuietButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        containerColor = MaterialTheme.appSurfaces.card,
        tonalElevation = 0.dp,
    )
}

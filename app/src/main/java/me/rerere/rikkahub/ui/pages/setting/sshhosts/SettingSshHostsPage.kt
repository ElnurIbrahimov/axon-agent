package me.rerere.rikkahub.ui.pages.setting.sshhosts

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.rikkahub.R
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

private const val TAG = "SettingSshHostsPage"

/** A private key file is a few KB; anything far larger is not one. */
private const val KEY_FILE_MAX_BYTES = 64 * 1024

/**
 * Settings › Connections › SSH hosts. He types the password or key here (or picks the key file);
 * the assistant only ever names the host. Saved secrets are never shown back, only "set".
 */
@Composable
fun SettingSshHostsPage(vm: SshHostsVM = koinViewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val toaster = LocalToaster.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<SshHostRow?>(null) }
    var adding by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<SshHostRow?>(null) }

    AppPage(
        title = stringResource(R.string.setting_page_ssh_hosts),
        floatingActionButton = {
            AppFab(
                onClick = { adding = true },
                icon = HugeIcons.Add01,
                contentDescription = stringResource(R.string.ssh_hosts_add),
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
                stringResource(R.string.ssh_hosts_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            if (!state.loading && state.hosts.isEmpty()) {
                Text(
                    stringResource(R.string.ssh_hosts_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp),
                )
            }
            if (state.hosts.isNotEmpty()) {
                val setWord = stringResource(R.string.ssh_hosts_secret_set)
                val notSetWord = stringResource(R.string.ssh_hosts_secret_not_set)
                val deleteLabel = stringResource(R.string.delete)
                AppCardGroup {
                    state.hosts.forEach { row ->
                        item(
                            onClick = { editing = row },
                            headlineContent = { Text(row.name) },
                            supportingContent = {
                                Text(
                                    "${row.user}@${row.host}:${row.port}\n" + stringResource(
                                        R.string.ssh_hosts_status_line,
                                        if (row.hasPassword) setWord else notSetWord,
                                        if (row.hasPrivateKey) setWord else notSetWord,
                                    ),
                                )
                            },
                            trailingContent = {
                                IconButton(onClick = { deleteTarget = row }) {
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
        SshHostEditor(
            existing = editing,
            onDismiss = {
                adding = false
                editing = null
            },
            onSave = { draft ->
                scope.launch {
                    val error = vm.save(draft)
                    if (error == null) {
                        adding = false
                        editing = null
                        toaster.show(resources.getString(R.string.ssh_hosts_saved), type = ToastType.Success)
                    } else {
                        toaster.show(resources.getString(error.messageRes()), type = ToastType.Error)
                    }
                }
            },
        )
    }

    AppConfirmDialog(
        show = deleteTarget != null,
        title = stringResource(R.string.ssh_hosts_delete_title, deleteTarget?.name.orEmpty()),
        confirmText = stringResource(R.string.delete),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            deleteTarget?.let { target -> scope.launch { vm.delete(target.name) } }
            deleteTarget = null
        },
        onDismiss = { deleteTarget = null },
        destructive = true,
    ) {
        Text(stringResource(R.string.ssh_hosts_delete_body))
    }
}

private fun SshHostSaveError.messageRes(): Int = when (this) {
    SshHostSaveError.NAME_REQUIRED -> R.string.ssh_hosts_error_name
    SshHostSaveError.HOST_REQUIRED -> R.string.ssh_hosts_error_host
    SshHostSaveError.USER_REQUIRED -> R.string.ssh_hosts_error_user
    SshHostSaveError.BAD_PORT -> R.string.ssh_hosts_error_port
    SshHostSaveError.NAME_TAKEN -> R.string.ssh_hosts_error_name_taken
    SshHostSaveError.STORE_UNAVAILABLE -> R.string.ssh_hosts_error_store
}

@Composable
private fun SshHostEditor(
    existing: SshHostRow?,
    onDismiss: () -> Unit,
    onSave: (SshHostDraft) -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    // Plain remember, not rememberSaveable: typed secrets must not land in the saved-state bundle.
    var draft by remember(existing) {
        mutableStateOf(
            SshHostDraft(
                originalName = existing?.name,
                name = existing?.name.orEmpty(),
                host = existing?.host.orEmpty(),
                port = (existing?.port ?: 22).toString(),
                user = existing?.user.orEmpty(),
            ),
        )
    }
    var keyFromFile by remember { mutableStateOf(false) }
    val pickKey = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val text = readKeyFile(context, uri)
                if (text == null) {
                    toaster.show(resources.getString(R.string.ssh_hosts_key_import_failed), type = ToastType.Error)
                } else {
                    draft = draft.copy(privateKey = text, clearPrivateKey = false)
                    keyFromFile = true
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(if (existing == null) R.string.ssh_hosts_add_title else R.string.ssh_hosts_edit_title))
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AppTextField(
                    value = draft.name,
                    onValueChange = { draft = draft.copy(name = it) },
                    labelText = stringResource(R.string.ssh_hosts_field_name),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                AppTextField(
                    value = draft.host,
                    onValueChange = { draft = draft.copy(host = it) },
                    labelText = stringResource(R.string.ssh_hosts_field_host),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppTextField(
                        value = draft.port,
                        onValueChange = { draft = draft.copy(port = it.filter(Char::isDigit).take(5)) },
                        labelText = stringResource(R.string.ssh_hosts_field_port),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    AppTextField(
                        value = draft.user,
                        onValueChange = { draft = draft.copy(user = it) },
                        labelText = stringResource(R.string.ssh_hosts_field_user),
                        singleLine = true,
                        modifier = Modifier.weight(2f),
                    )
                }
                SecretField(
                    label = stringResource(R.string.ssh_hosts_field_password),
                    value = draft.password,
                    saved = existing?.hasPassword == true && !draft.clearPassword,
                    // Typing a new secret after Remove replaces it rather than staying removed.
                    onValueChange = { draft = draft.copy(password = it, clearPassword = draft.clearPassword && it.isBlank()) },
                    onClear = { draft = draft.copy(password = "", clearPassword = true) },
                    singleLine = true,
                )
                SecretField(
                    label = stringResource(R.string.ssh_hosts_field_private_key),
                    value = draft.privateKey,
                    saved = existing?.hasPrivateKey == true && !draft.clearPrivateKey,
                    onValueChange = {
                        draft = draft.copy(privateKey = it, clearPrivateKey = draft.clearPrivateKey && it.isBlank())
                        keyFromFile = false
                    },
                    onClear = {
                        draft = draft.copy(privateKey = "", clearPrivateKey = true)
                        keyFromFile = false
                    },
                    singleLine = false,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AppQuietButton(onClick = { pickKey.launch(arrayOf("*/*")) }, accent = true) {
                        Text(stringResource(R.string.ssh_hosts_import_key))
                    }
                    if (keyFromFile) {
                        Text(
                            stringResource(R.string.ssh_hosts_key_loaded),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                SecretField(
                    label = stringResource(R.string.ssh_hosts_field_passphrase),
                    value = draft.passphrase,
                    saved = existing?.hasPassphrase == true && !draft.clearPassphrase,
                    onValueChange = { draft = draft.copy(passphrase = it, clearPassphrase = draft.clearPassphrase && it.isBlank()) },
                    onClear = { draft = draft.copy(passphrase = "", clearPassphrase = true) },
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            AppPrimaryButton(onClick = { onSave(draft) }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = {
            AppQuietButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        containerColor = MaterialTheme.appSurfaces.card,
        tonalElevation = 0.dp,
    )
}

/** A write-only field: what he types is hidden, and a saved value only reads "set". */
@Composable
private fun SecretField(
    label: String,
    value: String,
    saved: Boolean,
    onValueChange: (String) -> Unit,
    onClear: () -> Unit,
    singleLine: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        AppTextField(
            value = value,
            onValueChange = onValueChange,
            labelText = label,
            singleLine = singleLine,
            minLines = if (singleLine) 1 else 2,
            maxLines = if (singleLine) 1 else 4,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(if (saved) R.string.ssh_hosts_secret_keep_hint else R.string.ssh_hosts_secret_not_set),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (saved) {
                AppQuietButton(onClick = onClear) { Text(stringResource(R.string.ssh_hosts_secret_remove)) }
            }
        }
    }
}

/** The picked file as text, or null when it cannot be read or is far too large for a key. */
private suspend fun readKeyFile(context: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
    try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            // API 26 has no readNBytes: read in chunks and stop past the cap.
            val out = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(8 * 1024)
            while (out.size() <= KEY_FILE_MAX_BYTES) {
                val n = input.read(chunk)
                if (n < 0) break
                out.write(chunk, 0, n)
            }
            if (out.size() > KEY_FILE_MAX_BYTES) null else out.toString(Charsets.UTF_8.name()).takeIf { it.isNotBlank() }
        }
    } catch (e: Exception) {
        Log.w(TAG, "Could not read the picked key file", e)
        null
    }
}

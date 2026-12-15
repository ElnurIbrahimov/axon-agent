package me.rerere.rikkahub.ui.pages.backup.tabs

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.hugeicons.stroke.Upload02
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.sync.S3BackupItem
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.backup.BackupVM
import me.rerere.rikkahub.ui.pages.backup.components.BackupItemsPicker
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.UiState
import me.rerere.rikkahub.utils.fileSizeToString
import me.rerere.rikkahub.utils.onError
import me.rerere.rikkahub.utils.onLoading
import me.rerere.rikkahub.utils.onSuccess
import me.rerere.rikkahub.utils.toLocalDateTime
import java.time.Instant
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton

@Composable
fun S3Tab(
    vm: BackupVM,
    onShowRestartDialog: () -> Unit
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val s3Config = settings.s3Config
    val backupItemsState by vm.s3BackupItems.collectAsStateWithLifecycle()
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showBackupFiles by remember { mutableStateOf(false) }
    var restoringItemId by remember { mutableStateOf<String?>(null) }
    // Destructive actions confirm first (restore replaces data; a remote
    // delete is unrecoverable).
    var pendingDeleteItem by remember { mutableStateOf<S3BackupItem?>(null) }
    var pendingRestoreItem by remember { mutableStateOf<S3BackupItem?>(null) }
    var isBackingUp by remember { mutableStateOf(false) }

    fun updateS3Config(newConfig: S3Config) {
        vm.updateSettings { latest -> latest.copy(s3Config = newConfig) }
    }

    // Test, restore and back up wait until the target is filled in.
    val configured = s3Config.endpoint.isNotBlank() && s3Config.bucket.isNotBlank()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // What leaves the phone here, and what it needs first.
            Text(
                text = stringResource(R.string.backup_page_cloud_encrypted),
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // A saved server on the internet over plain http: Axon no longer connects to it.
            if (me.rerere.rikkahub.data.sync.isPublicHttpSyncEndpoint(s3Config.endpoint)) {
                Text(
                    text = stringResource(R.string.backup_sync_public_http),
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                    color = androidx.compose.material3.MaterialTheme.colorScheme.error,
                )
            }

            AppCardGroup {
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_s3_endpoint)) },
                    supportingContent = {
                        AppTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = s3Config.endpoint,
                            onValueChange = { updateS3Config(s3Config.copy(endpoint = it.trim())) },
                            placeholder = { Text("https://s3.amazonaws.com") },
                            singleLine = true
                        )
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_s3_access_key_id)) },
                    supportingContent = {
                        AppTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = s3Config.accessKeyId,
                            onValueChange = { updateS3Config(s3Config.copy(accessKeyId = it.trim())) },
                            singleLine = true
                        )
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_s3_secret_access_key)) },
                    supportingContent = {
                        var passwordVisible by remember { mutableStateOf(false) }
                        AppTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = s3Config.secretAccessKey,
                            // Don't trim secrets (same rationale as the WebDAV password field).
                            onValueChange = { updateS3Config(s3Config.copy(secretAccessKey = it)) },
                            visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                val image = if (passwordVisible) {
                                    HugeIcons.ViewOff
                                } else {
                                    HugeIcons.View
                                }
                                IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                    Icon(imageVector = image, contentDescription = stringResource(if (passwordVisible) R.string.accessibility_hide_password else R.string.accessibility_show_password))
                                }
                            },
                            singleLine = true
                        )
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_s3_bucket)) },
                    supportingContent = {
                        AppTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = s3Config.bucket,
                            onValueChange = { updateS3Config(s3Config.copy(bucket = it.trim())) },
                            placeholder = { Text("my-bucket") },
                            singleLine = true
                        )
                    },
                )
                row(
                    title = R.string.backup_page_s3_path_style,
                    subtitle = R.string.backup_page_s3_path_style_desc,
                    checked = s3Config.pathStyle,
                    onCheckedChange = { updateS3Config(s3Config.copy(pathStyle = it)) },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_s3_region)) },
                    supportingContent = {
                        AppTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = s3Config.region,
                            onValueChange = { updateS3Config(s3Config.copy(region = it.trim())) },
                            placeholder = { Text("auto") },
                            singleLine = true
                        )
                    },
                )
            }

            AppCardGroup {
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_backup_items)) },
                    supportingContent = {
                        BackupItemsPicker(
                            entries = S3Config.BackupItem.entries,
                            selected = s3Config.items,
                            label = { item ->
                                when (item) {
                                    S3Config.BackupItem.DATABASE -> stringResource(R.string.backup_page_chat_records)
                                    S3Config.BackupItem.FILES -> stringResource(R.string.backup_page_files)
                                    S3Config.BackupItem.WORKSPACE -> stringResource(R.string.backup_page_workspace_files)
                                    S3Config.BackupItem.CREDENTIALS -> stringResource(R.string.backup_page_credentials)
                                }
                            },
                            showCredentialsWarning = S3Config.BackupItem.CREDENTIALS in s3Config.items,
                            onCheckedChange = { item, checked ->
                                val newItems = if (checked) {
                                    s3Config.items + item
                                } else {
                                    s3Config.items - item
                                }
                                updateS3Config(s3Config.copy(items = newItems))
                            },
                        )
                    },
                )
            }
        }

        HorizontalDivider()
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
        ) {
            AppSecondaryButton(
                onClick = {
                    scope.launch {
                        try {
                            vm.testS3()
                            toaster.show(
                                context.getString(R.string.backup_page_connection_success),
                                type = ToastType.Success
                            )
                        } catch (e: Exception) {
                            e.printStackTrace()
                            toaster.show(
                                context.getString(
                                    R.string.backup_page_connection_failed,
                                    e.message ?: ""
                                ),
                                type = ToastType.Error
                            )
                        }
                    }
                },
                enabled = configured,
            ) {
                Text(stringResource(R.string.backup_page_test_connection))
            }
            AppSecondaryButton(
                onClick = {
                    vm.loadS3BackupFileItems()
                    showBackupFiles = true
                },
                enabled = configured,
            ) {
                Text(stringResource(R.string.backup_page_restore))
            }

            AppPrimaryButton(
                onClick = {
                    scope.launch {
                        isBackingUp = true
                        runCatching {
                            vm.backupToS3()
                            vm.loadS3BackupFileItems()
                            toaster.show(
                                context.getString(R.string.backup_page_backup_success),
                                type = ToastType.Success
                            )
                        }.onFailure {
                            it.printStackTrace()
                            toaster.show(
                                it.message ?: context.getString(R.string.backup_page_unknown_error),
                                type = ToastType.Error
                            )
                        }
                        isBackingUp = false
                    }
                },
                enabled = configured && !isBackingUp
            ) {
                if (isBackingUp) {
                    CircularWavyProgressIndicator(
                        modifier = Modifier.size(18.dp)
                    )
                } else {
                    Icon(HugeIcons.Upload02, contentDescription = null, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    if (isBackingUp) {
                        stringResource(R.string.backup_page_backing_up)
                    } else {
                        stringResource(R.string.backup_page_backup_now)
                    }
                )
            }
        }
    }

    if (showBackupFiles) {
        AppBottomSheet(
            onDismissRequest = {
                showBackupFiles = false
            },
            sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.8f)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    stringResource(R.string.backup_page_s3_backup_files),
                    modifier = Modifier.fillMaxWidth()
                )
                backupItemsState.onSuccess {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(it) { item ->
                            // Destructive actions run from a confirm, not
                            // straight off the menu tap (restore replaces data; delete is
                            // unrecoverable).
                            val doDelete: () -> Unit = {
                                scope.launch {
                                    runCatching {
                                        vm.deleteS3BackupFile(item)
                                        toaster.show(
                                            context.getString(R.string.backup_page_delete_success),
                                            type = ToastType.Success
                                        )
                                        vm.loadBackupFileItems()
                                    }.onFailure { err ->
                                        err.printStackTrace()
                                        toaster.show(
                                            context.getString(
                                                R.string.backup_page_delete_failed,
                                                err.message ?: ""
                                            ),
                                            type = ToastType.Error
                                        )
                                    }
                                }
                            }
                            val doRestore: () -> Unit = {
                                scope.launch {
                                    restoringItemId = item.displayName
                                    runCatching {
                                        val contents = vm.restoreFromS3(item = item)
                                        toaster.show(
                                            context.getString(
                                                R.string.backup_page_restore_success_detail,
                                                contents.summary(),
                                            ),
                                            type = ToastType.Success
                                        )
                                        showBackupFiles = false
                                        onShowRestartDialog()
                                    }.onFailure { err ->
                                        err.printStackTrace()
                                        toaster.show(
                                            context.getString(
                                                R.string.backup_page_restore_failed,
                                                err.message ?: ""
                                            ),
                                            type = ToastType.Error
                                        )
                                    }
                                    restoringItemId = null
                                }
                            }
                            S3BackupItemCard(
                                item = item,
                                isRestoring = restoringItemId == item.displayName,
                                onDelete = { pendingDeleteItem = item },
                                onRestore = { pendingRestoreItem = item },
                            )
                            AppConfirmDialog(
                                show = pendingDeleteItem === item,
                                title = stringResource(R.string.backup_delete_confirm_title),
                                confirmText = stringResource(R.string.delete),
                                dismissText = stringResource(R.string.cancel),
                                onConfirm = {
                                    pendingDeleteItem = null
                                    doDelete()
                                },
                                onDismiss = { pendingDeleteItem = null },
                                destructive = true,
                                text = { Text(stringResource(R.string.backup_delete_confirm_body, item.displayName)) },
                            )
                            AppConfirmDialog(
                                show = pendingRestoreItem === item,
                                title = stringResource(R.string.backup_restore_confirm_title),
                                confirmText = stringResource(R.string.backup_page_restore_now),
                                dismissText = stringResource(R.string.cancel),
                                onConfirm = {
                                    pendingRestoreItem = null
                                    doRestore()
                                },
                                onDismiss = { pendingRestoreItem = null },
                                destructive = true,
                                text = { Text(stringResource(R.string.backup_restore_confirm_body, item.displayName)) },
                            )
                        }
                    }
                }.onError {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.backup_page_loading_failed, it.message ?: ""),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }.onLoading {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularWavyProgressIndicator()
                    }
                }
            }
        }
    }
}

@Composable
private fun S3BackupItemCard(
    item: S3BackupItem,
    isRestoring: Boolean = false,
    onDelete: (S3BackupItem) -> Unit = {},
    onRestore: (S3BackupItem) -> Unit = {},
) {
    // A flat raised tile, not a card: it sits on the files sheet, which is already the card colour.
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.appSurfaces.raised)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = item.displayName,
            style = MaterialTheme.typography.titleMedium
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = item.lastModified.toLocalDateTime(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = item.size.fileSizeToString(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AppQuietButton(
                onClick = {
                    onDelete(item)
                },
                enabled = !isRestoring
            ) {
                Text(stringResource(R.string.backup_page_delete))
            }
            AppPrimaryButton(
                onClick = {
                    onRestore(item)
                },
                enabled = !isRestoring
            ) {
                if (isRestoring) {
                    CircularWavyProgressIndicator(
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    if (isRestoring) {
                        stringResource(R.string.backup_page_restoring)
                    } else {
                        stringResource(R.string.backup_page_restore_now)
                    }
                )
            }
        }
    }
}

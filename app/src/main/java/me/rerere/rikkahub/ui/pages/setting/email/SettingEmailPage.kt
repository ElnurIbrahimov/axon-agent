package me.rerere.rikkahub.ui.pages.setting.email

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.email.EmailFailure
import me.rerere.rikkahub.data.email.EmailSaveResult
import me.rerere.rikkahub.data.email.EmailSecurity
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import me.rerere.rikkahub.ui.components.ui.AppFilterChip
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.ui.components.ui.AppTextField
import me.rerere.rikkahub.ui.context.LocalToaster
import org.koin.androidx.compose.koinViewModel

/**
 * Settings › Connections › Email: one IMAP account, read-only. He picks a provider (or types a
 * server), his address and an app password; "Test connection" logs in, opens the inbox read-only
 * and counts its messages. The password is never shown back.
 */
@Composable
fun SettingEmailPage(vm: EmailAccountVM = koinViewModel()) {
    val account by vm.account.collectAsStateWithLifecycle()
    val toaster = LocalToaster.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()

    // Plain remember, not rememberSaveable: the typed password must not land in the saved-state bundle.
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf(EmailSecurity.TLS.defaultPort.toString()) }
    var security by remember { mutableStateOf(EmailSecurity.TLS) }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    // The saved account fills the form once it is read.
    LaunchedEffect(account) {
        account?.let {
            host = it.host
            port = it.port.toString()
            security = it.security
            user = it.user
        }
    }

    AppPage(title = stringResource(R.string.setting_page_email)) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.email_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(stringResource(R.string.email_presets), style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EmailPreset.entries.forEach { preset ->
                    AppFilterChip(
                        selected = host == preset.host,
                        onClick = {
                            host = preset.host
                            port = preset.port.toString()
                            security = preset.security
                        },
                        label = { Text(stringResource(preset.labelRes())) },
                    )
                }
            }
            Text(
                stringResource(R.string.email_help_gmail),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            AppTextField(
                value = host,
                onValueChange = { host = it.trim() },
                labelText = stringResource(R.string.email_field_host),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EmailSecurity.entries.forEach { mode ->
                    AppFilterChip(
                        selected = security == mode,
                        onClick = {
                            // The port follows the mode while it is still the other mode's default.
                            if (port == security.defaultPort.toString()) port = mode.defaultPort.toString()
                            security = mode
                        },
                        label = { Text(stringResource(mode.labelRes())) },
                    )
                }
            }
            AppTextField(
                value = port,
                onValueChange = { typed -> port = typed.filter(Char::isDigit).take(5) },
                labelText = stringResource(R.string.email_field_port),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            AppTextField(
                value = user,
                onValueChange = { user = it },
                labelText = stringResource(R.string.email_field_user),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )
            AppTextField(
                value = password,
                onValueChange = { password = it },
                labelText = stringResource(R.string.email_field_password),
                supportingText = account?.let { { Text(stringResource(R.string.email_password_keep_hint)) } },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppPrimaryButton(
                    enabled = !busy,
                    onClick = {
                        scope.launch {
                            val result = vm.save(host, port, security, user, password)
                            if (result == EmailSaveResult.SAVED) {
                                password = ""
                                toaster.show(resources.getString(R.string.email_saved), type = ToastType.Success)
                            } else {
                                toaster.show(resources.getString(result.messageRes()), type = ToastType.Error)
                            }
                        }
                    },
                ) { Text(stringResource(R.string.save)) }
                AppSecondaryButton(
                    enabled = !busy && account != null,
                    onClick = {
                        busy = true
                        status = resources.getString(R.string.email_testing)
                        scope.launch {
                            status = when (val result = vm.test()) {
                                is EmailTestResult.Ok -> resources.getString(R.string.email_test_ok, result.messages)
                                is EmailTestResult.Failed -> resources.getString(result.failure.messageRes())
                                EmailTestResult.NoAccount -> resources.getString(R.string.email_test_no_account)
                            }
                            busy = false
                        }
                    },
                ) { Text(stringResource(R.string.email_test)) }
            }
            status?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            if (account != null) {
                AppQuietButton(onClick = { confirmDelete = true }) { Text(stringResource(R.string.email_delete)) }
            }
        }
    }

    AppConfirmDialog(
        show = confirmDelete,
        title = stringResource(R.string.email_delete_title),
        confirmText = stringResource(R.string.delete),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            confirmDelete = false
            scope.launch {
                vm.delete()
                host = ""
                user = ""
                password = ""
                status = null
            }
        },
        onDismiss = { confirmDelete = false },
        destructive = true,
    ) {
        Text(stringResource(R.string.email_delete_body))
    }
}

private fun EmailPreset.labelRes(): Int = when (this) {
    EmailPreset.GMAIL -> R.string.email_preset_gmail
    EmailPreset.YANDEX -> R.string.email_preset_yandex
}

private fun EmailSecurity.labelRes(): Int = when (this) {
    EmailSecurity.TLS -> R.string.email_security_tls
    EmailSecurity.STARTTLS -> R.string.email_security_starttls
}

private fun EmailSaveResult.messageRes(): Int = when (this) {
    EmailSaveResult.SAVED -> R.string.email_saved
    EmailSaveResult.BAD_HOST -> R.string.email_error_host
    EmailSaveResult.BAD_PORT -> R.string.email_error_port
    EmailSaveResult.PLAINTEXT_PORT -> R.string.email_error_plaintext_port
    EmailSaveResult.BAD_USER -> R.string.email_error_user
    EmailSaveResult.BAD_PASSWORD -> R.string.email_error_password
    EmailSaveResult.PASSWORD_AGAIN -> R.string.email_error_password_again
    EmailSaveResult.STORE_UNAVAILABLE -> R.string.email_error_store
}

private fun EmailFailure.messageRes(): Int = when (this) {
    EmailFailure.WRONG_PASSWORD -> R.string.email_error_wrong_password
    EmailFailure.IMAP_OFF -> R.string.email_error_imap_off
    EmailFailure.TLS -> R.string.email_error_tls
    EmailFailure.UNREACHABLE -> R.string.email_error_unreachable
    EmailFailure.FAILED -> R.string.email_error_failed
}

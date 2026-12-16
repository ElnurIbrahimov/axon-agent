package me.rerere.rikkahub.ui.pages.setting

import android.content.Intent
import android.os.Build

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.Stop
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.service.WebServerService
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.PermissionLocalNetwork
import me.rerere.rikkahub.ui.components.ui.permission.PermissionNotification
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.web.WebServerManager
import me.rerere.rikkahub.web.WebSessions
import me.rerere.rikkahub.web.PairingCodeHub
import me.rerere.rikkahub.web.PairingCodes
import org.koin.compose.koinInject
import java.io.File
import java.text.DateFormat
import java.util.Date

@Composable
fun SettingWebPage() {
    val webServerManager: WebServerManager = koinInject()
    val settingsStore: SettingsStore = koinInject()
    val settings = LocalSettings.current
    val serverState by webServerManager.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    @Suppress("DEPRECATION")  // LocalClipboard requires a suspend-friendly callsite refactor
    val clipboardManager = LocalClipboardManager.current
    val toaster = LocalToaster.current
    val copiedText = stringResource(R.string.copied)
    var portText by remember(settings.webServerPort) {
        mutableStateOf(settings.webServerPort.toString())
    }
    var accessPasswordText by remember(settings.webServerAccessPassword) {
        mutableStateOf(settings.webServerAccessPassword)
    }
    var passwordVisible by remember {
        mutableStateOf(false)
    }

    // Named browser sessions for this server. The web server
    // writes the same JSON file; this screen lists it and revokes one device at a time.
    val sessionRevokedText = stringResource(R.string.setting_page_web_server_sessions_revoked)
    // The server's own instance: a revoke here takes effect on the very next request.
    val sharedSessions: WebSessions = koinInject()
    var webSessions by remember { mutableStateOf<List<WebSessions.Session>>(emptyList()) }
    fun reloadWebSessions() {
        scope.launch {
            webSessions = withContext(Dispatchers.IO) { sharedSessions.list().asReversed() }
        }
    }
    fun revokeWebSession(id: String) {
        scope.launch {
            withContext(Dispatchers.IO) { sharedSessions.revoke(id) }
            toaster.show(sessionRevokedText)
            reloadWebSessions()
        }
    }
    LaunchedEffect(serverState.isRunning) { reloadWebSessions() }

    // Pairing: the phone shows a 2-minute single-use numeric code
    // that the browser exchanges for its own named session (no shared-password typing on the
    // client device). The code is cleared when this screen leaves the composition.
    var pairingCode by remember { mutableStateOf<PairingCodes.ActiveCode?>(null) }
    var pairingNowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(pairingCode) {
        while (pairingCode != null) {
            delay(1_000)
            pairingNowMillis = System.currentTimeMillis()
            if ((pairingCode?.expiresAt ?: 0L) <= pairingNowMillis) pairingCode = null
        }
    }
    DisposableEffect(Unit) {
        onDispose { PairingCodeHub.codes.clear() }
    }

    val permissionState = rememberPermissionState(
        permissions = buildSet {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(PermissionNotification)
            }
            // Android 17 gates LAN sockets behind ACCESS_LOCAL_NETWORK; only
            // request when the user has chosen non-localhost mode.
            if (Build.VERSION.SDK_INT >= 37 && !settings.webServerLocalhostOnly) {
                add(PermissionLocalNetwork)
            }
        },
    )
    PermissionManager(permissionState = permissionState)

    var pendingStart by remember { mutableStateOf(false) }

    fun startWebServer() {
        val intent = Intent(context, WebServerService::class.java).apply {
            action = WebServerService.ACTION_START
            putExtra(WebServerService.EXTRA_PORT, settings.webServerPort)
            putExtra(WebServerService.EXTRA_LOCALHOST_ONLY, settings.webServerLocalhostOnly)
        }
        context.startForegroundService(intent)
        scope.launch {
            settingsStore.update { it.copy(webServerEnabled = true) }
        }
    }

    LaunchedEffect(permissionState.allPermissionsGranted) {
        if (pendingStart && permissionState.allPermissionsGranted) {
            pendingStart = false
            startWebServer()
        }
    }

    fun copyUrl(url: String) {
        clipboardManager.setText(AnnotatedString(url))
        toaster.show(copiedText)
    }

    AppPage(
        title = stringResource(R.string.setting_page_web_server),
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = {
                    if (serverState.isLoading) return@ExtendedFloatingActionButton
                    if (!serverState.isRunning) {
                        if (permissionState.allPermissionsGranted) {
                            startWebServer()
                        } else {
                            pendingStart = true
                            permissionState.requestPermissions()
                        }
                    } else {
                        val intent = Intent(context, WebServerService::class.java).apply {
                            action = WebServerService.ACTION_STOP
                        }
                        context.startService(intent)
                        scope.launch {
                            settingsStore.update { it.copy(webServerEnabled = false) }
                        }
                    }
                },
                icon = {
                    if (serverState.isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp),
                            strokeWidth = 3.dp,
                        )
                    } else {
                        Icon(
                            imageVector = if (serverState.isRunning) HugeIcons.Stop else HugeIcons.Play,
                            contentDescription = null,
                        )
                    }
                },
                text = {
                    Text(
                        if (serverState.isRunning) {
                            stringResource(R.string.setting_page_web_server_stop)
                        } else {
                            stringResource(R.string.setting_page_web_server_start)
                        }
                    )
                },
                containerColor = if (serverState.isRunning) {
                    MaterialTheme.colorScheme.errorContainer
                } else {
                    MaterialTheme.colorScheme.primaryContainer
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            // Extra bottom room so the extended FAB never covers the last card.
            contentPadding = padding + PaddingValues(top = 8.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                AppCardGroup(modifier = Modifier.fillMaxWidth()) {
                    item(
                        headlineContent = {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                AppTextField(
                                    value = portText,
                                    onValueChange = { value ->
                                        portText = value.filter { it.isDigit() }
                                        val port = portText.toIntOrNull()
                                        if (port != null && port in 1024..65535) {
                                            scope.launch {
                                                settingsStore.update { it.copy(webServerPort = port) }
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    labelText = stringResource(R.string.setting_page_web_server_port),
                                    supportingText = { Text(stringResource(R.string.setting_page_web_server_port_desc)) },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    isError = portText.toIntOrNull()?.let { it !in 1024..65535 } ?: true,
                                    enabled = !serverState.isRunning,
                                )
                            }
                        },
                    )
                    row(
                        title = R.string.setting_page_web_server_localhost_only,
                        subtitle = R.string.setting_page_web_server_localhost_only_desc,
                        checked = settings.webServerLocalhostOnly,
                        onCheckedChange = { checked ->
                            scope.launch {
                                settingsStore.update {
                                    it.copy(webServerLocalhostOnly = checked)
                                }
                            }
                        },
                        // 运行中不允许切换 需重启服务生效
                        enabled = !serverState.isRunning,
                    )
                    item(
                        headlineContent = {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                AppTextField(
                                    value = accessPasswordText,
                                    // Local state only; persistence happens on focus
                                    // loss below (every keystroke used to rewrite the secret).
                                    onValueChange = { value -> accessPasswordText = value },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .onFocusChanged { state ->
                                            // Persist when the field loses focus, and
                                            // only when the value actually changed.
                                            if (!state.isFocused && accessPasswordText != settings.webServerAccessPassword) {
                                                scope.launch {
                                                    settingsStore.update {
                                                        it.copy(webServerAccessPassword = accessPasswordText)
                                                    }
                                                }
                                            }
                                        },
                                    labelText = stringResource(R.string.setting_page_web_server_password),
                                    supportingText = {
                                        // The note states the consequences of
                                        // changing the password (open web sessions sign out).
                                        Column {
                                            Text(
                                                stringResource(R.string.setting_page_web_server_password_desc) +
                                                    "\n\n" +
                                                    stringResource(R.string.setting_page_web_server_password_note)
                                            )
                                            // Wi-Fi mode refuses a short password (WebServerManager); say so here first.
                                            if (me.rerere.rikkahub.web.wifiModePasswordTooShort(settings.webServerLocalhostOnly, accessPasswordText)) {
                                                Text(
                                                    stringResource(R.string.web_password_too_short_hint),
                                                    color = MaterialTheme.colorScheme.error,
                                                )
                                            }
                                        }
                                    },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                    visualTransformation = if (passwordVisible) {
                                        VisualTransformation.None
                                    } else {
                                        PasswordVisualTransformation()
                                    },
                                    trailingIcon = {
                                        IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                            Icon(
                                                imageVector = if (passwordVisible) HugeIcons.ViewOff else HugeIcons.View,
                                                contentDescription = stringResource(if (passwordVisible) R.string.accessibility_hide_password else R.string.accessibility_show_password)
                                            )
                                        }
                                    },
                                    singleLine = true,
                                )
                            }
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_web_server_sessions_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_web_server_sessions_desc)) },
                    )
                    if (webSessions.isEmpty()) {
                        item(
                            headlineContent = { Text(stringResource(R.string.setting_page_web_server_sessions_empty)) },
                        )
                    } else {
                        webSessions.forEach { session ->
                            item(
                                headlineContent = { Text(session.name) },
                                supportingContent = {
                                    Text(
                                        stringResource(
                                            R.string.setting_page_web_server_sessions_last_seen,
                                            DateFormat.getDateTimeInstance().format(Date(session.lastSeenAt)),
                                        )
                                    )
                                },
                                trailingContent = {
                                    IconButton(onClick = { revokeWebSession(session.id) }) {
                                        Icon(
                                            imageVector = HugeIcons.Delete01,
                                            contentDescription = stringResource(
                                                R.string.setting_page_web_server_sessions_revoke,
                                            ),
                                        )
                                    }
                                },
                            )
                        }
                    }
                    item(
                        headlineContent = {
                            val activeCode = pairingCode
                            if (activeCode != null) {
                                Text(
                                    text = activeCode.code.chunked(3).joinToString(" "),
                                    style = MaterialTheme.typography.headlineSmall,
                                )
                            } else {
                                Text(stringResource(R.string.setting_page_web_pair_title))
                            }
                        },
                        supportingContent = {
                            val activeCode = pairingCode
                            if (activeCode != null) {
                                Text(
                                    stringResource(
                                        R.string.setting_page_web_pair_expiry,
                                        ((activeCode.expiresAt - pairingNowMillis) / 1000).coerceAtLeast(0),
                                    )
                                )
                            } else {
                                Text(stringResource(R.string.setting_page_web_pair_desc))
                            }
                        },
                        trailingContent = {
                            AppPrimaryButton(
                                onClick = {
                                    pairingCode = PairingCodeHub.codes.create()
                                    pairingNowMillis = System.currentTimeMillis()
                                },
                            ) {
                                Text(stringResource(R.string.setting_page_web_pair_generate))
                            }
                        },
                    )
                    if (serverState.isRunning) {
                        val port = serverState.port
                        if (!serverState.localhostOnly) {
                            // Wi-Fi mode is HTTPS through the TLS front; nothing listens on
                            // localhost:port then, so the local address is not offered.
                            val lanUrl = "https://${serverState.address ?: "localhost"}:$port"
                            item(
                                onClick = { copyUrl(lanUrl) },
                                headlineContent = { Text(stringResource(R.string.setting_page_web_server_lan_address)) },
                                supportingContent = { Text(lanUrl) },
                            )

                            if (serverState.hostname != null) {
                                val mdnsUrl = "https://${serverState.hostname}:$port"
                                item(
                                    onClick = { copyUrl(mdnsUrl) },
                                    headlineContent = { Text(stringResource(R.string.setting_page_web_server_mdns_address)) },
                                    supportingContent = { Text(mdnsUrl) },
                                )
                            }

                            val fingerprint = serverState.tlsFingerprint
                            if (fingerprint != null) {
                                item(
                                    onClick = { copyUrl(fingerprint) },
                                    headlineContent = { Text(stringResource(R.string.setting_page_web_tls_fingerprint)) },
                                    supportingContent = {
                                        Column {
                                            Text(text = fingerprint, fontFamily = FontFamily.Monospace)
                                            Text(stringResource(R.string.setting_page_web_tls_fingerprint_desc))
                                        }
                                    },
                                )
                            }
                        } else {
                            val localUrl = "http://localhost:$port"
                            item(
                                onClick = { copyUrl(localUrl) },
                                headlineContent = { Text(stringResource(R.string.setting_page_web_server_local_address)) },
                                supportingContent = { Text(localUrl) },
                            )
                        }
                    }
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_web_server_address_note)) },
                        supportingContent = {
                            Text(stringResource(R.string.setting_page_web_server_address_note_desc))
                        },
                    )
                    if (serverState.error != null) {
                        item(
                            headlineContent = {
                                Text(
                                    text = stringResource(R.string.setting_page_web_server_error),
                                    color = MaterialTheme.colorScheme.error
                                )
                            },
                            supportingContent = {
                                Text(
                                    text = serverState.error ?: "",
                                    color = MaterialTheme.colorScheme.error
                                )
                            },
                        )
                    }
                }
            }
        }
    }
}

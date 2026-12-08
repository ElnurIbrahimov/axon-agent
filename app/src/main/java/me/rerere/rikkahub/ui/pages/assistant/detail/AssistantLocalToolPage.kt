package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.foundation.layout.fillMaxWidth
import me.rerere.rikkahub.utils.only
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.onGloballyPositioned
import android.Manifest
import android.os.Build
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import kotlinx.coroutines.launch
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.ToolPreset
import me.rerere.rikkahub.data.ai.tools.applyToolPreset
import me.rerere.rikkahub.data.ai.tools.matchToolPreset
import me.rerere.rikkahub.data.ai.tools.local.PermissionHelper
import me.rerere.rikkahub.data.ai.tools.local.TermuxIntegration
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import me.rerere.rikkahub.shizuku.ShizukuManager
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppCheck
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.writeClipboardText
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf
import rikka.shizuku.Shizuku
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.Switch

private const val TAG = "AssistantLocalToolPage"

@Composable
fun AssistantLocalToolPage(id: String) {
    val vm: AssistantDetailVM = koinViewModel(
        parameters = {
            parametersOf(id)
        }
    )
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    // The presets come first; Advanced opens the full switch list and back returns from it.
    var advanced by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = advanced) { advanced = false }

    AppPage(title = stringResource(R.string.assistant_page_tab_local_tools)) { padding ->
        if (advanced) {
            AssistantLocalToolContent(
                contentPadding = padding,
                assistant = assistant,
                onUpdate = { vm.update(it) },
                // Transform-based path used by the per-tool toggles. Each tap runs inside
                // SettingsStore.update's mutex against the genuinely-current Assistant, so
                // rapid taps no longer race + clobber each other (was: tap A then B then C
                // could land with only C persisted because each tap snapshotted the same
                // pre-A Assistant from `assistant.value`).
                onUpdateAssistant = { transform -> vm.updateAssistant(transform) },
            )
        } else {
            ToolPresetContent(
                contentPadding = padding,
                assistant = assistant,
                onApply = { preset, hasNfc ->
                    vm.updateAssistant { current -> applyToolPreset(current, preset, hasNfc) }
                },
                onOpenAdvanced = { advanced = true },
            )
        }
    }
}

/** The presets, in the order the page lists them, with their title and description. */
private val TOOL_PRESET_ROWS = listOf(
    Triple(ToolPreset.Basic, R.string.assistant_page_local_tools_preset_basic_title, R.string.assistant_page_local_tools_preset_basic_desc),
    Triple(ToolPreset.PhoneControl, R.string.assistant_page_local_tools_preset_phone_title, R.string.assistant_page_local_tools_preset_phone_desc),
    Triple(ToolPreset.Everything, R.string.assistant_page_local_tools_preset_everything_title, R.string.assistant_page_local_tools_preset_everything_desc),
)

/**
 * The page's first view: one row per preset with a check on the one the switches match, a
 * Custom row when they match none, and Advanced for the full list. A preset never replaces his
 * own mix of switches without asking first.
 */
@Composable
private fun ToolPresetContent(
    contentPadding: PaddingValues,
    assistant: Assistant,
    onApply: (ToolPreset, Boolean) -> Unit,
    onOpenAdvanced: () -> Unit,
) {
    val ctx = LocalContext.current
    val hasNfc = remember {
        ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_NFC)
    }
    val current = matchToolPreset(assistant.localTools, hasNfc)
    var pendingPreset by rememberSaveable { mutableStateOf<ToolPreset?>(null) }

    pendingPreset?.let { preset ->
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { pendingPreset = null },
            title = { Text(stringResource(R.string.assistant_page_local_tools_preset_replace_title)) },
            text = { Text(stringResource(R.string.assistant_page_local_tools_preset_replace_message)) },
            confirmButton = {
                AppPrimaryButton(onClick = {
                    pendingPreset = null
                    onApply(preset, hasNfc)
                }) {
                    Text(stringResource(R.string.assistant_page_local_tools_preset_replace_confirm))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { pendingPreset = null }) {
                    Text(stringResource(R.string.assistant_page_cancel))
                }
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding)
            .padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppCardGroup {
            TOOL_PRESET_ROWS.forEach { (preset, title, description) ->
                item(
                    onClick = {
                        if (preset != current) {
                            // A new assistant's starting switches are nothing he picked: no question.
                            if (current == null && assistant.localTools != Assistant().localTools) {
                                pendingPreset = preset
                            } else {
                                onApply(preset, hasNfc)
                            }
                        }
                    },
                    supportingContent = {
                        Text(stringResource(description), style = MaterialTheme.typography.bodySmall)
                    },
                    trailingContent = { AppCheck(checked = preset == current, onCheckedChange = null) },
                ) {
                    Text(stringResource(title))
                }
            }
            if (current == null) {
                item(
                    onClick = onOpenAdvanced,
                    supportingContent = {
                        Text(
                            stringResource(R.string.assistant_page_local_tools_preset_custom_desc),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    },
                    trailingContent = { AppCheck(checked = true, onCheckedChange = null) },
                ) {
                    Text(stringResource(R.string.assistant_page_local_tools_preset_custom_title))
                }
            }
        }
        AppCardGroup {
            row(
                title = R.string.assistant_page_local_tools_advanced_title,
                subtitle = R.string.assistant_page_local_tools_advanced_desc,
                onClick = onOpenAdvanced,
            )
        }
    }
}

@Composable
private fun AssistantLocalToolContent(
    contentPadding: PaddingValues,
    assistant: Assistant,
    onUpdate: (Assistant) -> Unit,
    onUpdateAssistant: ((Assistant) -> Assistant) -> Unit,
) {
    fun toggleLocalTool(option: LocalToolOption, enabled: Boolean) {
        // Use the transform path so rapid taps (especially through a permission-grant
        // round-trip to system Settings) all serialise against the actual current state
        // instead of whatever stale snapshot the recomposition was holding.
        onUpdateAssistant { current ->
            current.copy(
                localTools = if (enabled) current.localTools + option
                else current.localTools - option,
            )
        }
    }

    // Setup-hint popups for toggles whose successful enable depends on user setup the
    // toggle itself can't perform: Termux's allow-external-apps property, the Telegram
    // bot token, and the cross-tool dependency hint for cron. Each is gated to fire at
    // most once per visit to this screen, and only when the missing thing is actually
    // missing (e.g. Termux dialog is suppressed if the integration was already verified
    // recently; Telegram dialog is suppressed if a token is on file).
    val ctx = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val telegramBotPreferences = koinInject<TelegramBotPreferences>()
    val externalAutomationConfig = koinInject<me.rerere.rikkahub.automation.ExternalAutomationConfig>()
    val automationToken by externalAutomationConfig.tokenFlow.collectAsStateWithLifecycle(initialValue = null)
    val tokenCopiedText = stringResource(R.string.external_automation_token_copied)
    // Hardware-availability gate for the NFC toggle: a device with no NFC chip can never
    // run the nfc tools, so the toggle is shown disabled with a "no NFC hardware" subtitle
    // rather than letting the user enable a tool that would only ever error.
    val hasNfc = remember {
        ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_NFC)
    }

    // Shizuku's permission result arrives asynchronously via this listener, not an Activity
    // callback (see ShizukuManager.requestPermission), so requestPermission() below needs one
    // registered to satisfy that contract. This page doesn't surface the result in its own UI
    // (Settings -> Shizuku owns the status display); it just logs the outcome.
    DisposableEffect(Unit) {
        val permissionResult = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
            val granted = grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED
            Log.d(TAG, "Shizuku permission request result: granted=$granted")
        }
        ShizukuManager.addRequestPermissionResultListener(permissionResult)
        onDispose {
            ShizukuManager.removeRequestPermissionResultListener(permissionResult)
        }
    }

    var showTermuxPostGrantDialog by remember { mutableStateOf(false) }
    var showTelegramNoTokenDialog by remember { mutableStateOf(false) }
    var showWorkflowsHintDialog by remember { mutableStateOf(false) }
    var termuxDialogShownThisVisit by remember { mutableStateOf(false) }
    var telegramDialogShownThisVisit by remember { mutableStateOf(false) }
    var cronToastShownThisVisit by remember { mutableStateOf(false) }
    var workflowsDialogShownThisVisit by remember { mutableStateOf(false) }

    val cronHintText = stringResource(R.string.assistant_page_local_tools_cron_jobs_toast_hint)
    val termuxCommand = stringResource(R.string.assistant_page_local_tools_termux_postgrant_command)
    val termuxCopiedText = stringResource(R.string.assistant_page_local_tools_termux_postgrant_copied)

    if (showTermuxPostGrantDialog) {
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { showTermuxPostGrantDialog = false },
            title = { Text(stringResource(R.string.assistant_page_local_tools_termux_postgrant_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.assistant_page_local_tools_termux_postgrant_message))
                    androidx.compose.material3.Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Text(
                            text = termuxCommand,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            ),
                            modifier = Modifier.padding(8.dp),
                        )
                    }
                }
            },
            confirmButton = {
                AppPrimaryButton(onClick = {
                    ctx.writeClipboardText(termuxCommand)
                    toaster.show(termuxCopiedText)
                    showTermuxPostGrantDialog = false
                }) {
                    Text(stringResource(R.string.assistant_page_local_tools_termux_postgrant_copy))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { showTermuxPostGrantDialog = false }) {
                    Text(stringResource(R.string.assistant_page_local_tools_dialog_dismiss))
                }
            },
        )
    }

    if (showTelegramNoTokenDialog) {
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { showTelegramNoTokenDialog = false },
            title = { Text(stringResource(R.string.assistant_page_local_tools_telegram_notoken_title)) },
            text = { Text(stringResource(R.string.assistant_page_local_tools_telegram_notoken_message)) },
            confirmButton = {
                AppPrimaryButton(onClick = { showTelegramNoTokenDialog = false }) {
                    Text(stringResource(R.string.assistant_page_local_tools_dialog_dismiss))
                }
            },
        )
    }

    if (showWorkflowsHintDialog) {
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { showWorkflowsHintDialog = false },
            title = { Text(stringResource(R.string.assistant_page_local_tools_workflows_hint_title)) },
            text = { Text(stringResource(R.string.assistant_page_local_tools_workflows_hint_message)) },
            confirmButton = {
                AppPrimaryButton(onClick = { showWorkflowsHintDialog = false }) {
                    Text(stringResource(R.string.assistant_page_local_tools_dialog_dismiss))
                }
            },
        )
    }

    // U8g - twelve sections: chips under the bar jump straight to one.
    val scrollState = rememberScrollState()
    val sectionTops = remember { androidx.compose.runtime.mutableStateMapOf<String, Int>() }
    val jumpScope = rememberCoroutineScope()
    Column(modifier = Modifier.fillMaxSize()) {
    me.rerere.rikkahub.ui.components.ui.SectionJumpChips(
        sections = LOCAL_TOOL_SECTIONS,
        modifier = Modifier.padding(top = contentPadding.calculateTopPadding()),
        onJump = { key -> sectionTops[key]?.let { y -> jumpScope.launch { scrollState.animateScrollTo(y) } } },
    )
    // The padding sits inside the scroll, so the content scrolls under the bars.
    Column(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .verticalScroll(scrollState)
            .padding(contentPadding.only(start = true, end = true, bottom = true))
            .padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Built-in tools section
        AppCardGroup(
            modifier = Modifier.onGloballyPositioned { sectionTops["existing"] = it.positionInParent().y.toInt() },
            title = stringResource(R.string.assistant_page_local_tools_section_existing),
        ) {
            row(
                title = R.string.assistant_page_local_tools_tool_search_title,
                subtitle = R.string.assistant_page_local_tools_tool_search_desc,
                checked = assistant.toolSearchEnabled,
                onCheckedChange = { enabled ->
                    onUpdateAssistant { current -> current.copy(toolSearchEnabled = enabled) }
                },
            )
            row(
                title = R.string.assistant_page_local_tools_javascript_engine_title,
                subtitle = R.string.assistant_page_local_tools_javascript_engine_desc,
                checked = assistant.localTools.contains(LocalToolOption.JavascriptEngine),
                onCheckedChange = { toggleLocalTool(LocalToolOption.JavascriptEngine, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_time_info_title,
                subtitle = R.string.assistant_page_local_tools_time_info_desc,
                checked = assistant.localTools.contains(LocalToolOption.TimeInfo),
                onCheckedChange = { toggleLocalTool(LocalToolOption.TimeInfo, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_weather_title,
                subtitle = R.string.assistant_page_local_tools_weather_desc,
                checked = assistant.localTools.contains(LocalToolOption.Weather),
                onCheckedChange = { toggleLocalTool(LocalToolOption.Weather, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_clipboard_title,
                subtitle = R.string.assistant_page_local_tools_clipboard_desc,
                checked = assistant.localTools.contains(LocalToolOption.Clipboard),
                onCheckedChange = { toggleLocalTool(LocalToolOption.Clipboard, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_tts_title,
                subtitle = R.string.assistant_page_local_tools_tts_desc,
                checked = assistant.localTools.contains(LocalToolOption.Tts),
                onCheckedChange = { toggleLocalTool(LocalToolOption.Tts, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_ask_user_title,
                subtitle = R.string.assistant_page_local_tools_ask_user_desc,
                checked = assistant.localTools.contains(LocalToolOption.AskUser),
                onCheckedChange = { toggleLocalTool(LocalToolOption.AskUser, it) },
            )
        }

        // Device info section
        AppCardGroup(
            modifier = Modifier.onGloballyPositioned { sectionTops["device_info"] = it.positionInParent().y.toInt() },
            title = stringResource(R.string.assistant_page_local_tools_section_device_info),
        ) {
            row(
                title = R.string.assistant_page_local_tools_battery_title,
                subtitle = R.string.assistant_page_local_tools_battery_desc,
                checked = assistant.localTools.contains(LocalToolOption.Battery),
                onCheckedChange = { toggleLocalTool(LocalToolOption.Battery, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_audio_info_title,
                subtitle = R.string.assistant_page_local_tools_audio_info_desc,
                checked = assistant.localTools.contains(LocalToolOption.AudioInfo),
                onCheckedChange = { toggleLocalTool(LocalToolOption.AudioInfo, it) },
            )
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_telephony_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_telephony_desc), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.TelephonyInfo),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.TelephonyInfo, it) },
                        requiredRuntimePerms = listOf(Manifest.permission.READ_PHONE_STATE),
                    )
                }
            )
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_wifi_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_wifi_desc), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.WifiInfo),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.WifiInfo, it) },
                        requiredRuntimePerms = listOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION,
                        ),
                    )
                }
            )
            row(
                title = R.string.assistant_page_local_tools_sensors_title,
                subtitle = R.string.assistant_page_local_tools_sensors_desc,
                checked = assistant.localTools.contains(LocalToolOption.Sensors),
                onCheckedChange = { toggleLocalTool(LocalToolOption.Sensors, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_storage_title,
                subtitle = R.string.assistant_page_local_tools_storage_desc,
                checked = assistant.localTools.contains(LocalToolOption.StorageInfo),
                onCheckedChange = { toggleLocalTool(LocalToolOption.StorageInfo, it) },
            )
        }

        // Output section
        AppCardGroup(
            modifier = Modifier.onGloballyPositioned { sectionTops["output"] = it.positionInParent().y.toInt() },
            title = stringResource(R.string.assistant_page_local_tools_section_output),
        ) {
            row(
                title = R.string.assistant_page_local_tools_toast_title,
                subtitle = R.string.assistant_page_local_tools_toast_desc,
                checked = assistant.localTools.contains(LocalToolOption.Toast),
                onCheckedChange = { toggleLocalTool(LocalToolOption.Toast, it) },
            )
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_notification_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_notification_desc), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.Notification),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.Notification, it) },
                        requiredRuntimePerms = listOf(Manifest.permission.POST_NOTIFICATIONS),
                    )
                }
            )
            row(
                title = R.string.assistant_page_local_tools_share_title,
                subtitle = R.string.assistant_page_local_tools_share_desc,
                checked = assistant.localTools.contains(LocalToolOption.Share),
                onCheckedChange = { toggleLocalTool(LocalToolOption.Share, it) },
            )
        }

        // Hardware control section
        AppCardGroup(
            modifier = Modifier.onGloballyPositioned { sectionTops["hardware"] = it.positionInParent().y.toInt() },
            title = stringResource(R.string.assistant_page_local_tools_section_hardware),
        ) {
            row(
                title = R.string.assistant_page_local_tools_torch_title,
                subtitle = R.string.assistant_page_local_tools_torch_desc,
                checked = assistant.localTools.contains(LocalToolOption.Torch),
                onCheckedChange = { toggleLocalTool(LocalToolOption.Torch, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_vibrate_title,
                subtitle = R.string.assistant_page_local_tools_vibrate_desc,
                checked = assistant.localTools.contains(LocalToolOption.Vibrate),
                onCheckedChange = { toggleLocalTool(LocalToolOption.Vibrate, it) },
            )
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_brightness_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_brightness_desc), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.Brightness),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.Brightness, it) },
                        requiresWriteSettings = true,
                    )
                }
            )
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_volume_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_volume_desc), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.Volume),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.Volume, it) },
                        requiresDndAccess = true,
                    )
                }
            )
        }

        // Personal data section
        AppCardGroup(
            modifier = Modifier.onGloballyPositioned { sectionTops["personal_data"] = it.positionInParent().y.toInt() },
            title = stringResource(R.string.assistant_page_local_tools_section_personal_data),
        ) {
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_location_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_location_desc), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.Location),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.Location, it) },
                        requiredRuntimePerms = listOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION,
                        ),
                    )
                }
            )
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_calendar_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_calendar_desc), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.Calendar),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.Calendar, it) },
                        // Read for calendar_query and Today's agenda; write for the direct edits.
                        requiredRuntimePerms = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR),
                    )
                }
            )
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_contacts_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_contacts_desc), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.Contacts),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.Contacts, it) },
                        requiredRuntimePerms = listOf(Manifest.permission.READ_CONTACTS),
                    )
                }
            )
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_call_log_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_call_log_desc), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.CallLog),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.CallLog, it) },
                        requiredRuntimePerms = listOf(Manifest.permission.READ_CALL_LOG),
                    )
                }
            )
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_sms_inbox_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_sms_inbox_desc), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.SmsInbox),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.SmsInbox, it) },
                        requiredRuntimePerms = listOf(Manifest.permission.READ_SMS),
                    )
                }
            )
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_camera_photo_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_camera_photo_desc), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.CameraPhoto),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.CameraPhoto, it) },
                        requiredRuntimePerms = listOf(Manifest.permission.CAMERA),
                    )
                }
            )
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_mic_recorder_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_mic_recorder_desc), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.MicRecorder),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.MicRecorder, it) },
                        requiredRuntimePerms = listOf(Manifest.permission.RECORD_AUDIO),
                    )
                }
            )
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_speech_to_text_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_speech_to_text_desc), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.SpeechToText),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.SpeechToText, it) },
                        requiredRuntimePerms = listOf(Manifest.permission.RECORD_AUDIO),
                    )
                }
            )
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_fingerprint_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_fingerprint_desc), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.Fingerprint),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.Fingerprint, it) },
                        requiredRuntimePerms = listOf(Manifest.permission.USE_BIOMETRIC),
                    )
                }
            )
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_notifications_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_notifications_desc), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.NotificationListener),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.NotificationListener, it) },
                        requiresNotificationListener = true,
                    )
                }
            )
        }

        // Media section
        AppCardGroup(
            modifier = Modifier.onGloballyPositioned { sectionTops["media"] = it.positionInParent().y.toInt() },
            title = stringResource(R.string.assistant_page_local_tools_section_media),
        ) {
            row(
                title = R.string.assistant_page_local_tools_media_player_title,
                subtitle = R.string.assistant_page_local_tools_media_player_desc,
                checked = assistant.localTools.contains(LocalToolOption.MediaPlayer),
                onCheckedChange = { toggleLocalTool(LocalToolOption.MediaPlayer, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_media_scanner_title,
                subtitle = R.string.assistant_page_local_tools_media_scanner_desc,
                checked = assistant.localTools.contains(LocalToolOption.MediaScanner),
                onCheckedChange = { toggleLocalTool(LocalToolOption.MediaScanner, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_media_generation_title,
                subtitle = R.string.assistant_page_local_tools_media_generation_desc,
                checked = assistant.localTools.contains(LocalToolOption.MediaGeneration),
                onCheckedChange = { toggleLocalTool(LocalToolOption.MediaGeneration, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_download_title,
                subtitle = R.string.assistant_page_local_tools_download_desc,
                checked = assistant.localTools.contains(LocalToolOption.Download),
                onCheckedChange = { toggleLocalTool(LocalToolOption.Download, it) },
            )
        }

        AppCardGroup(
            modifier = Modifier.onGloballyPositioned { sectionTops["automation"] = it.positionInParent().y.toInt() },
            title = stringResource(R.string.assistant_page_local_tools_section_automation),
        ) {
            row(
                title = R.string.assistant_page_local_tools_cron_jobs_title,
                subtitle = R.string.assistant_page_local_tools_cron_jobs_desc,
                checked = assistant.localTools.contains(LocalToolOption.CronJobs),
                onCheckedChange = { newValue ->
                    toggleLocalTool(LocalToolOption.CronJobs, newValue)
                    if (newValue && !cronToastShownThisVisit) {
                        cronToastShownThisVisit = true
                        toaster.show(cronHintText)
                    }
                },
            )
        }

        AppCardGroup(
            modifier = Modifier.onGloballyPositioned { sectionTops["files"] = it.positionInParent().y.toInt() },
            title = stringResource(R.string.assistant_page_local_tools_section_files),
        ) {
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_files_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_files_desc), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.Files),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.Files, it) },
                        // MANAGE_EXTERNAL_STORAGE is a special "appop" permission. Without it,
                        // File.listFiles() on shared storage paths only returns subdirectories
                        // and the app's own creations — every pre-existing file is hidden.
                        requiresAllFilesAccess = true,
                    )
                }
            )
        }

        AppCardGroup(
            modifier = Modifier.onGloballyPositioned { sectionTops["network"] = it.positionInParent().y.toInt() },
            title = stringResource(R.string.assistant_page_local_tools_section_network),
        ) {
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_ssh_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_ssh_desc), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.Ssh),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.Ssh, it) },
                        // Android 17 (API 37) blocks LAN socket access without
                        // ACCESS_LOCAL_NETWORK. SSH is the canonical case — every
                        // saved host lives on someone's WiFi/VPN. On older API
                        // levels the permission doesn't exist; the request silently
                        // no-ops since the manifest-declared permission isn't
                        // dangerous-protection there.
                        requiredRuntimePerms = if (Build.VERSION.SDK_INT >= 37) {
                            listOf(android.Manifest.permission.ACCESS_LOCAL_NETWORK)
                        } else emptyList(),
                    )
                }
            )
            row(
                title = R.string.assistant_page_local_tools_telegram_title,
                subtitle = R.string.assistant_page_local_tools_telegram_desc,
                checked = assistant.localTools.contains(LocalToolOption.TelegramBot),
                onCheckedChange = { newValue ->
                    toggleLocalTool(LocalToolOption.TelegramBot, newValue)
                    if (newValue && !telegramDialogShownThisVisit) {
                        scope.launch {
                            if (telegramBotPreferences.current().token.isBlank()) {
                                telegramDialogShownThisVisit = true
                                showTelegramNoTokenDialog = true
                            }
                        }
                    }
                },
            )
            row(
                title = R.string.assistant_page_local_tools_mcp_control_title,
                subtitle = R.string.assistant_page_local_tools_mcp_control_desc,
                checked = assistant.localTools.contains(LocalToolOption.McpControl),
                onCheckedChange = { toggleLocalTool(LocalToolOption.McpControl, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_external_automation_title,
                subtitle = R.string.assistant_page_local_tools_external_automation_desc,
                checked = assistant.localTools.contains(LocalToolOption.ExternalAutomation),
                onCheckedChange = { toggleLocalTool(LocalToolOption.ExternalAutomation, it) },
            )
            if (assistant.localTools.contains(LocalToolOption.ExternalAutomation)) {
                item(
                    headlineContent = { Text(stringResource(R.string.external_automation_token_title)) },
                    supportingContent = {
                        ExternalAutomationTokenPanel(
                            token = automationToken,
                            onCopy = { token ->
                                copySensitive(ctx, "token", token)
                                toaster.show(tokenCopiedText)
                            },
                            onRegenerate = { scope.launch { externalAutomationConfig.regenerateToken() } },
                        )
                    },
                )
            }
            row(
                title = R.string.assistant_page_local_tools_reliability_title,
                subtitle = R.string.assistant_page_local_tools_reliability_desc,
                checked = assistant.localTools.contains(LocalToolOption.Reliability),
                onCheckedChange = { toggleLocalTool(LocalToolOption.Reliability, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_sub_agents_title,
                subtitle = R.string.assistant_page_local_tools_sub_agents_desc,
                checked = assistant.localTools.contains(LocalToolOption.SubAgents),
                onCheckedChange = { toggleLocalTool(LocalToolOption.SubAgents, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_cost_guards_title,
                subtitle = R.string.assistant_page_local_tools_cost_guards_desc,
                checked = assistant.localTools.contains(LocalToolOption.CostGuards),
                onCheckedChange = { toggleLocalTool(LocalToolOption.CostGuards, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_workflows_title,
                subtitle = R.string.assistant_page_local_tools_workflows_desc,
                checked = assistant.localTools.contains(LocalToolOption.Workflows),
                onCheckedChange = { newValue ->
                    toggleLocalTool(LocalToolOption.Workflows, newValue)
                    // Workflows depend on a mix of runtime grants the toggle itself
                    // can't request (geofence needs background-location, notification
                    // triggers need notification-listener, app-launch triggers need
                    // accessibility, BT triggers need BLUETOOTH_CONNECT). Surface a
                    // one-time hint at enable so the user knows what to grant when
                    // they author a workflow whose trigger needs it.
                    if (newValue && !workflowsDialogShownThisVisit) {
                        workflowsDialogShownThisVisit = true
                        showWorkflowsHintDialog = true
                    }
                },
            )
            row(
                title = R.string.assistant_page_local_tools_skill_import_title,
                subtitle = R.string.assistant_page_local_tools_skill_import_desc,
                checked = assistant.localTools.contains(LocalToolOption.SkillImport),
                onCheckedChange = { toggleLocalTool(LocalToolOption.SkillImport, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_js_skills_title,
                subtitle = R.string.assistant_page_local_tools_js_skills_desc,
                checked = assistant.localTools.contains(LocalToolOption.JsSkills),
                onCheckedChange = { toggleLocalTool(LocalToolOption.JsSkills, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_system_intents_title,
                subtitle = R.string.assistant_page_local_tools_system_intents_desc,
                checked = assistant.localTools.contains(LocalToolOption.SystemIntents),
                onCheckedChange = { toggleLocalTool(LocalToolOption.SystemIntents, it) },
            )
        }

        AppCardGroup(
            modifier = Modifier.onGloballyPositioned { sectionTops["browser"] = it.positionInParent().y.toInt() },
            title = stringResource(R.string.assistant_page_local_tools_section_browser),
        ) {
            row(
                title = R.string.assistant_page_local_tools_browser_title,
                subtitle = R.string.assistant_page_local_tools_browser_desc,
                checked = assistant.localTools.contains(LocalToolOption.Browser),
                onCheckedChange = { toggleLocalTool(LocalToolOption.Browser, it) },
            )
        }

        // Phase 25 — Phase 3 second cut + ExternalStorage + Archive.
        AppCardGroup(
            modifier = Modifier.onGloballyPositioned { sectionTops["privileged"] = it.positionInParent().y.toInt() },
            title = stringResource(R.string.assistant_page_local_tools_section_privileged),
        ) {
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_sms_send_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_sms_send_desc), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.SmsSend),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.SmsSend, it) },
                        requiredRuntimePerms = listOf(Manifest.permission.SEND_SMS),
                    )
                }
            )
            row(
                title = R.string.assistant_page_local_tools_wallpaper_title,
                subtitle = R.string.assistant_page_local_tools_wallpaper_desc,
                checked = assistant.localTools.contains(LocalToolOption.Wallpaper),
                onCheckedChange = { toggleLocalTool(LocalToolOption.Wallpaper, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_keystore_title,
                subtitle = R.string.assistant_page_local_tools_keystore_desc,
                checked = assistant.localTools.contains(LocalToolOption.Keystore),
                onCheckedChange = { toggleLocalTool(LocalToolOption.Keystore, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_nfc_title,
                subtitle = if (hasNfc) {
                    R.string.assistant_page_local_tools_nfc_desc
                } else {
                    R.string.assistant_page_local_tools_nfc_unavailable
                },
                checked = hasNfc && assistant.localTools.contains(LocalToolOption.Nfc),
                // Guard the callback too: even if the switch is somehow toggled,
                // a device with no NFC chip never gets the tool enabled.
                onCheckedChange = { if (hasNfc) toggleLocalTool(LocalToolOption.Nfc, it) },
                enabled = hasNfc,
            )
            row(
                title = R.string.assistant_page_local_tools_external_storage_title,
                subtitle = R.string.assistant_page_local_tools_external_storage_desc,
                checked = assistant.localTools.contains(LocalToolOption.ExternalStorage),
                onCheckedChange = { toggleLocalTool(LocalToolOption.ExternalStorage, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_archive_title,
                subtitle = R.string.assistant_page_local_tools_archive_desc,
                checked = assistant.localTools.contains(LocalToolOption.Archive),
                onCheckedChange = { toggleLocalTool(LocalToolOption.Archive, it) },
            )
            row(
                title = R.string.assistant_page_local_tools_shizuku_title,
                subtitle = R.string.assistant_page_local_tools_shizuku_desc,
                checked = assistant.localTools.contains(LocalToolOption.Shizuku),
                // Turning this on fires Shizuku's own consent flow immediately (mirrors the
                // request made from Settings -> Shizuku), so the app registers in the
                // Shizuku manager's Application list and the user sees the dialog right when
                // they express intent, instead of only after visiting that settings page. A
                // dead binder means there is nothing to request; Settings -> Shizuku owns the
                // setup guidance for that case. Always request when the binder is alive,
                // without gating on isPermissionGranted() first: on some devices/manager
                // versions checkSelfPermission() reports GRANTED even though the Shizuku
                // manager app has never actually seen this app, which made that gate skip the
                // request entirely. Shizuku no-ops the dialog when genuinely granted, so this
                // is harmless in the healthy case.
                onCheckedChange = { enabled ->
                    toggleLocalTool(LocalToolOption.Shizuku, enabled)
                    if (enabled && ShizukuManager.isBinderAlive()) {
                        val selfPermission = runCatching { Shizuku.checkSelfPermission() }
                            .getOrElse { "error: ${it.message}" }
                        val rationale = runCatching { Shizuku.shouldShowRequestPermissionRationale() }
                            .getOrElse { "error: ${it.message}" }
                        Log.d(
                            TAG,
                            "Shizuku permission request: binderAlive=true, " +
                                "checkSelfPermission=$selfPermission, " +
                                "shouldShowRequestPermissionRationale=$rationale"
                        )
                        ShizukuManager.requestPermission()
                    }
                },
            )
        }

        AppCardGroup(
            modifier = Modifier.onGloballyPositioned { sectionTops["screen_automation"] = it.positionInParent().y.toInt() },
            title = stringResource(R.string.assistant_page_local_tools_section_screen_automation),
        ) {
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_screen_automation_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_screen_automation_desc), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.ScreenAutomation),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.ScreenAutomation, it) },
                        requiresAccessibilityService = true,
                    )
                }
            )
            row(
                title = R.string.assistant_page_local_tools_app_launcher_title,
                subtitle = R.string.assistant_page_local_tools_app_launcher_desc,
                checked = assistant.localTools.contains(LocalToolOption.AppLauncher),
                onCheckedChange = { toggleLocalTool(LocalToolOption.AppLauncher, it) },
            )
            item(
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_termux_title))
                },
                supportingContent = {
                    TermuxStatusRowSubtitle(
                        enabled = assistant.localTools.contains(LocalToolOption.Termux),
                    )
                },
                trailingContent = {
                    PermissionedSwitch(
                        checked = assistant.localTools.contains(LocalToolOption.Termux),
                        onCheckedChange = { newValue ->
                            toggleLocalTool(LocalToolOption.Termux, newValue)
                            if (newValue && !termuxDialogShownThisVisit) {
                                // Skip the dialog if a recent successful verify proves the
                                // property file is already in place — nothing new to teach.
                                val recentlyVerified = TermuxIntegration.lastVerifiedOkAtMs > 0 &&
                                    (System.currentTimeMillis() - TermuxIntegration.lastVerifiedOkAtMs) < 24L * 60 * 60 * 1000
                                if (!recentlyVerified) {
                                    termuxDialogShownThisVisit = true
                                    showTermuxPostGrantDialog = true
                                }
                            }
                        },
                        // Termux's RUN_COMMAND service is gated behind a dangerous-level
                        // custom permission. Requesting it through the standard runtime flow
                        // pops the system dialog so termux_run_command works without an adb
                        // grant. If Termux is not installed the request silently no-ops.
                        requiredRuntimePerms = listOf("com.termux.permission.RUN_COMMAND"),
                    )
                }
            )
        }
    }
    }
}

/** U8g - the page's sections, in order, for the jump chips. */
private val LOCAL_TOOL_SECTIONS = listOf(
    "existing" to R.string.assistant_page_local_tools_section_existing,
    "device_info" to R.string.assistant_page_local_tools_section_device_info,
    "output" to R.string.assistant_page_local_tools_section_output,
    "hardware" to R.string.assistant_page_local_tools_section_hardware,
    "personal_data" to R.string.assistant_page_local_tools_section_personal_data,
    "media" to R.string.assistant_page_local_tools_section_media,
    "automation" to R.string.assistant_page_local_tools_section_automation,
    "files" to R.string.assistant_page_local_tools_section_files,
    "network" to R.string.assistant_page_local_tools_section_network,
    "browser" to R.string.assistant_page_local_tools_section_browser,
    "privileged" to R.string.assistant_page_local_tools_section_privileged,
    "screen_automation" to R.string.assistant_page_local_tools_section_screen_automation,
)

@Composable
private fun PermissionedSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    requiredRuntimePerms: List<String> = emptyList(),
    requiresWriteSettings: Boolean = false,
    requiresDndAccess: Boolean = false,
    requiresAccessibilityService: Boolean = false,
    requiresNotificationListener: Boolean = false,
    requiresAllFilesAccess: Boolean = false,
    enabled: Boolean = true,
) {
    val ctx = LocalContext.current
    val toaster = LocalToaster.current
    val deniedToastFmt = stringResource(R.string.assistant_page_local_tools_perm_denied_toast)

    var showDialog by remember { mutableStateOf(false) }
    var pendingSpecialResume by remember { mutableStateOf(false) }
    // Bumped on ON_RESUME so permissionMissing recomputes when the user returns from settings.
    var resumeTrigger by remember { mutableStateOf(0) }

    // Runtime permission launcher
    val runtimePermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val denied = results.filter { !it.value }.keys
        if (denied.isEmpty()) {
            onCheckedChange(true)
        } else {
            toaster.show(
                message = String.format(deniedToastFmt, denied.joinToString(", ")),
                type = ToastType.Error,
            )
        }
    }

    // Special permission settings launcher
    val specialPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        // result is ignored — actual check happens on ON_RESUME
    }

    // Lifecycle observer: handles both special-perm resume and re-evaluating
    // the permissionMissing hint when the user returns from settings.
    // Keyed on lifecycleOwner only — the closure reads other state, so re-installing
    // on every state change would be wasteful (and was a measured perf bug across the
    // ~30 PermissionedSwitch instances rendered on this screen).
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTrigger++
                if (pendingSpecialResume) {
                    val granted = when {
                        requiresWriteSettings -> PermissionHelper.hasWriteSettings(ctx)
                        requiresDndAccess -> PermissionHelper.hasDndAccess(ctx)
                        requiresAccessibilityService -> PermissionHelper.hasAccessibilityService(ctx)
                        requiresNotificationListener -> PermissionHelper.hasNotificationListener(ctx)
                        requiresAllFilesAccess -> PermissionHelper.hasAllFilesAccess(ctx)
                        else -> false
                    }
                    pendingSpecialResume = false
                    if (granted) {
                        onCheckedChange(true)
                    } else {
                        val name = when {
                            requiresWriteSettings -> "WRITE_SETTINGS"
                            requiresDndAccess -> "DND access"
                            requiresAccessibilityService -> "Accessibility service"
                            requiresNotificationListener -> "Notification access"
                            requiresAllFilesAccess -> "All files access"
                            else -> ""
                        }
                        toaster.show(
                            message = String.format(deniedToastFmt, name),
                            type = ToastType.Error,
                        )
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    fun requestPermission() {
        when {
            requiresNotificationListener -> {
                if (PermissionHelper.hasNotificationListener(ctx)) {
                    onCheckedChange(true)
                } else {
                    showDialog = true
                }
            }

            requiresAccessibilityService -> {
                if (PermissionHelper.hasAccessibilityService(ctx)) {
                    onCheckedChange(true)
                } else {
                    showDialog = true
                }
            }

            requiresWriteSettings -> {
                if (PermissionHelper.hasWriteSettings(ctx)) {
                    onCheckedChange(true)
                } else {
                    showDialog = true
                }
            }

            requiresDndAccess -> {
                if (PermissionHelper.hasDndAccess(ctx)) {
                    onCheckedChange(true)
                } else {
                    showDialog = true
                }
            }

            requiresAllFilesAccess -> {
                if (PermissionHelper.hasAllFilesAccess(ctx)) {
                    onCheckedChange(true)
                } else {
                    showDialog = true
                }
            }

            requiredRuntimePerms.isNotEmpty() -> {
                if (PermissionHelper.hasRuntime(ctx, requiredRuntimePerms)) {
                    onCheckedChange(true)
                } else {
                    runtimePermLauncher.launch(requiredRuntimePerms.toTypedArray())
                }
            }

            else -> onCheckedChange(true)
        }
    }

    // Recomputed each ON_RESUME via resumeTrigger so the hint reflects any
    // permissions the user toggled in system settings while we were paused.
    // Key on a stable string derived from the perms list — Compose can't compare
    // raw List<String> for structural equality across recomps, so passing the list
    // directly invalidated this remember on every parent recomp.
    val permsKey = remember(requiredRuntimePerms) { requiredRuntimePerms.joinToString(",") }
    val permissionMissing = remember(checked, resumeTrigger, permsKey, requiresWriteSettings, requiresDndAccess, requiresAccessibilityService, requiresNotificationListener, requiresAllFilesAccess) {
        checked && when {
            requiredRuntimePerms.isNotEmpty() -> !PermissionHelper.hasRuntime(ctx, requiredRuntimePerms)
            requiresWriteSettings -> !PermissionHelper.hasWriteSettings(ctx)
            requiresDndAccess -> !PermissionHelper.hasDndAccess(ctx)
            requiresAccessibilityService -> !PermissionHelper.hasAccessibilityService(ctx)
            requiresNotificationListener -> !PermissionHelper.hasNotificationListener(ctx)
            requiresAllFilesAccess -> !PermissionHelper.hasAllFilesAccess(ctx)
            else -> false
        }
    }

    if (showDialog) {
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { showDialog = false },
            title = {
                Text(stringResource(R.string.assistant_page_local_tools_perm_special_dialog_title))
            },
            text = {
                Text(stringResource(R.string.assistant_page_local_tools_perm_special_dialog_message))
            },
            confirmButton = {
                AppPrimaryButton(onClick = {
                    showDialog = false
                    val intent = when {
                        requiresWriteSettings -> PermissionHelper.writeSettingsIntent(ctx)
                        requiresDndAccess -> PermissionHelper.dndAccessIntent(ctx)
                        requiresAccessibilityService -> PermissionHelper.accessibilitySettingsIntent()
                        requiresNotificationListener -> PermissionHelper.notificationListenerSettingsIntent()
                        requiresAllFilesAccess -> PermissionHelper.allFilesAccessIntent(ctx)
                        else -> null
                    }
                    if (intent != null) {
                        pendingSpecialResume = true
                        specialPermLauncher.launch(intent)
                    }
                }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { showDialog = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    Column(horizontalAlignment = Alignment.End) {
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = { newChecked ->
                if (!newChecked) {
                    onCheckedChange(false)
                    return@Switch
                }
                // Turning ON
                requestPermission()
            }
        )
        if (permissionMissing) {
            Text(
                text = stringResource(R.string.assistant_page_local_tools_perm_needed),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.clickable { requestPermission() },
            )
        }
    }
}

/**
 * Subtitle row for the Termux toggle: shows a colored dot summarising the integration
 * state plus a "Verify" affordance that runs an end-to-end smoke test (sends a tiny
 * command through Termux and waits for the result). The dot is ONLY green after a
 * successful verification within the last hour — that's the only signal that proves
 * `allow-external-apps=true` is actually in effect, since we cannot read Termux's
 * private home dir.
 */
@Composable
private fun TermuxStatusRowSubtitle(enabled: Boolean) {
    val ctx = LocalContext.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    val toaster = LocalToaster.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    var resumeTick by remember { mutableStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val staticState = remember(resumeTick) { TermuxIntegration.state(ctx) }

    var verifying by remember { mutableStateOf(false) }
    var lastVerifyError by remember { mutableStateOf<String?>(null) }

    // Reads the process-scoped timestamp from TermuxIntegration, backed by TermuxPreferences
    // so a successful verify keeps the dot green across app restarts too, not just navigation
    // within this session (GitHub #14). No recency window: matches SettingTermuxPage's rule.
    // resumeTick triggers a recompute on every onResume.
    val lastVerifiedOkAt = remember(resumeTick) { TermuxIntegration.lastVerifiedOkAtMs }
    val verified = lastVerifiedOkAt > 0

    // Untested is "not known yet", so it takes the neutral secondary colour, not the warning amber.
    val (dotColor, label) = when {
        staticState == TermuxIntegration.State.NOT_INSTALLED ->
            MaterialTheme.colorScheme.error to stringResource(R.string.assistant_page_local_tools_termux_status_not_installed)
        staticState == TermuxIntegration.State.NO_PERMISSION ->
            MaterialTheme.colorScheme.tertiary to stringResource(R.string.assistant_page_local_tools_termux_status_no_permission)
        verified ->
            MaterialTheme.appSurfaces.success to stringResource(R.string.assistant_page_local_tools_termux_status_ok)
        lastVerifyError != null ->
            MaterialTheme.colorScheme.error to (lastVerifyError ?: "")
        else ->
            MaterialTheme.colorScheme.onSurfaceVariant to stringResource(R.string.assistant_page_local_tools_termux_status_untested)
    }

    val verifyHint = stringResource(R.string.assistant_page_local_tools_termux_verify)
    val verifyingHint = stringResource(R.string.assistant_page_local_tools_termux_verifying)

    val canVerify = !verifying && enabled && staticState == TermuxIntegration.State.READY

    // Back from Termux after the setup command: check the link without waiting for a tap.
    androidx.compose.runtime.LaunchedEffect(resumeTick, enabled, staticState) {
        if (enabled && staticState == TermuxIntegration.State.READY && !verified && !verifying) {
            verifying = true
            try {
                if (TermuxIntegration.verify(ctx) == TermuxIntegration.VerifyResult.Ok) {
                    TermuxIntegration.markVerifiedOk()
                    resumeTick++
                }
            } finally {
                // Leaving for Termux mid-check cancels it; the row must not stay "verifying".
                verifying = false
            }
        }
    }

    androidx.compose.foundation.layout.Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .let { if (canVerify) it.clickable {
                if (verifying) return@clickable
                verifying = true
                lastVerifyError = null
                scope.launch {
                    val result = TermuxIntegration.verify(ctx)
                    verifying = false
                    when (result) {
                        TermuxIntegration.VerifyResult.Ok -> {
                            TermuxIntegration.markVerifiedOk()
                            resumeTick++  // force recompose so verifiedRecently flips
                            toaster.show(resources.getString(R.string.assistant_page_local_tools_termux_verify_ok))
                        }
                        TermuxIntegration.VerifyResult.AllowExternalAppsMissing -> {
                            TermuxIntegration.clearVerified()
                            resumeTick++
                            lastVerifyError = resources.getString(R.string.assistant_page_local_tools_termux_verify_props_missing)
                            toaster.show(lastVerifyError ?: "", type = ToastType.Error)
                        }
                        TermuxIntegration.VerifyResult.NoAnswer -> {
                            // Termux did not run at all (asleep, battery-restricted, never opened):
                            // not proof the setup is wrong, so a verified state stays.
                            resumeTick++
                            lastVerifyError = resources.getString(R.string.termux_verify_no_answer)
                            toaster.show(lastVerifyError ?: "", type = ToastType.Error)
                        }
                        TermuxIntegration.VerifyResult.NoPermission -> {
                            TermuxIntegration.clearVerified()
                            resumeTick++
                            lastVerifyError = resources.getString(R.string.assistant_page_local_tools_termux_verify_no_permission)
                            toaster.show(lastVerifyError ?: "", type = ToastType.Error)
                        }
                        TermuxIntegration.VerifyResult.NotInstalled -> {
                            TermuxIntegration.clearVerified()
                            resumeTick++
                            lastVerifyError = resources.getString(R.string.assistant_page_local_tools_termux_status_not_installed)
                        }
                        is TermuxIntegration.VerifyResult.UnexpectedOutput -> {
                            TermuxIntegration.clearVerified()
                            resumeTick++
                            lastVerifyError = resources.getString(R.string.assistant_page_local_tools_termux_verify_unexpected, result.stdout.take(60))
                            toaster.show(lastVerifyError ?: "", type = ToastType.Error)
                        }
                        is TermuxIntegration.VerifyResult.OtherError -> {
                            // Transient failure (Termux killed, timeout, etc), not proof the
                            // setup is wrong: don't erase a previously-verified state over it.
                            resumeTick++
                            lastVerifyError = result.message
                            toaster.show(result.message, type = ToastType.Error)
                        }
                    }
                }
            } else it }
    ) {
        androidx.compose.foundation.Canvas(
            modifier = Modifier.size(10.dp)
        ) {
            drawCircle(color = dotColor)
        }
        Text(
            text = if (verifying) verifyingHint
                   else if (canVerify && !verified) "$label · $verifyHint"
                   else label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

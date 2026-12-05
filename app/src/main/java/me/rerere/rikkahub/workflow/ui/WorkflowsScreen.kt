package me.rerere.rikkahub.workflow.ui


import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Connect
import me.rerere.hugeicons.stroke.Record
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.service.RikkaAccessibilityService
import me.rerere.rikkahub.ui.components.ui.AccessibilityRequiredDialog
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.EmptyState
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.RelativeTimeStrings
import me.rerere.rikkahub.utils.formatRelativeAgo
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import me.rerere.rikkahub.workflow.model.WorkflowRunStatus
import me.rerere.rikkahub.workflow.record.ScreenRecorder
import me.rerere.rikkahub.workflow.repository.WorkflowRepository.Loaded
import org.koin.androidx.compose.koinViewModel
import me.rerere.rikkahub.ui.components.ui.Switch

@Composable
fun WorkflowsScreen(vm: WorkflowsViewModel = koinViewModel()) {
    val nav = LocalNavController.current
    val workflows by vm.workflows.collectAsStateWithLifecycle()
    var showHowItWorks by remember { mutableStateOf(false) }

    // SOTA plan 5.3 - record mode: capture steps, review, save as a manual workflow.
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val recording by ScreenRecorder.recording.collectAsStateWithLifecycle()
    val recordedEvents by ScreenRecorder.events.collectAsStateWithLifecycle()
    var showRecordSheet by remember { mutableStateOf(false) }
    var showA11yDialog by remember { mutableStateOf(false) }
    var recordAssistantId by remember { mutableStateOf<String?>(null) }

    // Phase 4 - the recorder notification's stop action claims a review; open it here.
    LaunchedEffect(Unit) {
        if (ScreenRecorder.claimReview()) {
            recordAssistantId = vm.authoringAssistantId()
            showRecordSheet = true
        }
    }

    fun finishRecording() {
        ScreenRecorder.stop()
        scope.launch {
            recordAssistantId = vm.authoringAssistantId()
            showRecordSheet = true
        }
    }

    if (showHowItWorks) {
        AlertDialog(
            onDismissRequest = { showHowItWorks = false },
            title = { Text(stringResource(R.string.setting_page_workflows_how_it_works_dialog_title)) },
            text = { Text(stringResource(R.string.setting_page_workflows_how_it_works_dialog_body)) },
            confirmButton = {
                AppPrimaryButton(onClick = { showHowItWorks = false }) {
                    Text(stringResource(R.string.setting_page_workflows_how_it_works_dialog_dismiss))
                }
            },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
        )
    }

    AppPage(
        title = stringResource(R.string.setting_page_workflows),
        actions = {
            IconButton(
                onClick = {
                    when {
                        recording -> finishRecording()
                        RikkaAccessibilityService.instance == null ->
                            showA11yDialog = true

                        else -> ScreenRecorder.start(ctx)
                    }
                },
            ) {
                Icon(
                    imageVector = HugeIcons.Record,
                    contentDescription = stringResource(R.string.record_start),
                    tint = if (recording) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize()) {
            if (workflows.isEmpty()) {
                EmptyState(
                    icon = HugeIcons.Connect,
                    text = stringResource(R.string.setting_page_workflows_empty),
                    modifier = Modifier.padding(padding),
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = padding + PaddingValues(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(workflows, key = { it.entity.id }) { loaded ->
                        WorkflowRow(
                            loaded = loaded,
                            onToggle = { enabled -> vm.setEnabled(loaded.entity.id, enabled) },
                            onTap = { nav.navigate(Screen.WorkflowDetail(loaded.entity.id)) },
                        )
                    }
                    item {
                        AppQuietButton(
                            onClick = { showHowItWorks = true },
                            modifier = Modifier.padding(vertical = 8.dp),
                        ) {
                            Text(stringResource(R.string.setting_page_workflows_how_it_works))
                        }
                    }
                }
            }
            // Drawn after the list so the floating banner stays on top of the rows.
            if (recording) {
                RecordingBanner(
                    count = recordedEvents.size,
                    onStop = { finishRecording() },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(padding)
                        .padding(vertical = 6.dp),
                )
            }
        }
    }

    if (showA11yDialog) {
        AccessibilityRequiredDialog(
            onOpenSetup = {
                showA11yDialog = false
                nav.navigate(Screen.SettingAccessibility)
            },
            onDismiss = { showA11yDialog = false },
        )
    }

    // SOTA plan 5.3 - review + save the recording.
    if (showRecordSheet) {
        RecordWorkflowSheet(
            events = recordedEvents,
            authoringAssistantId = recordAssistantId,
            defaultName = stringResource(R.string.record_default_name) + " " + java.time.LocalDate.now(),
            onSave = { definition ->
                scope.launch {
                    val id = vm.saveRecorded(definition)
                    showRecordSheet = false
                    Toast.makeText(ctx, ctx.getString(R.string.record_saved), Toast.LENGTH_SHORT).show()
                    nav.navigate(Screen.WorkflowDetail(id))
                }
            },
            onDismiss = { showRecordSheet = false },
        )
    }
}

@Composable
private fun RecordingBanner(
    count: Int,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AppCard(
        modifier = modifier,
        contentPadding = PaddingValues(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "\u25CF",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.record_recording, count),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            AppQuietButton(onClick = onStop, accent = true) {
                Text(stringResource(R.string.record_stop))
            }
        }
    }
}

@Composable
private fun WorkflowRow(
    loaded: Loaded,
    onToggle: (Boolean) -> Unit,
    onTap: () -> Unit,
) {
    val rel = relativeStrings()
    val nowMs by rememberTickingNowMs()
    val triggerSummary = remember(loaded.definition) {
        oneLineTriggerSummary(loaded.definition)
    }
    val statusLine: String = when {
        loaded.entity.lastRunAtMs == null -> stringResource(R.string.setting_page_workflows_subtitle_never_run)
        else -> {
            val ago = formatRelativeAgo(loaded.entity.lastRunAtMs, nowMs, rel)
            when (loaded.entity.lastRunStatus) {
                WorkflowRunStatus.SUCCESS.name ->
                    stringResource(R.string.setting_page_workflows_subtitle_ran_success, ago)
                WorkflowRunStatus.FAILED.name ->
                    stringResource(R.string.setting_page_workflows_subtitle_ran_failed, ago)
                else ->
                    stringResource(R.string.setting_page_workflows_subtitle_ran_skipped, ago)
            }
        }
    }
    // Triggers whose OS precondition is off (notification-listener access /
    // location permission) were silent dead ends: the workflow showed "never run" forever.
    // Surface the requirement inline with a one-tap fix.
    val context = LocalContext.current
    val requirement: Pair<String, Intent?>? = when (val t = loaded.definition.trigger) {
        is TriggerSpec.NotificationReceived -> {
            val listenerOn = NotificationManagerCompat.getEnabledListenerPackages(context)
                .contains(context.packageName)
            if (listenerOn) {
                null
            } else {
                stringResource(R.string.workflow_trigger_requirement_notification) to
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            }
        }
        is TriggerSpec.GeofenceEnter, is TriggerSpec.GeofenceExit -> {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            if (granted) {
                null
            } else {
                stringResource(R.string.workflow_trigger_requirement_location) to
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null),
                    )
            }
        }
        else -> null
    }

    AppCard(onClick = onTap, contentPadding = PaddingValues(0.dp)) {
        ListItem(
            modifier = Modifier.fillMaxWidth(),
            headlineContent = { Text(loaded.entity.name) },
            supportingContent = {
                Column {
                    Text(
                        text = "${stringResource(R.string.setting_page_workflows_subtitle_when, triggerSummary)}\n$statusLine",
                        maxLines = 3,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    requirement?.let { (message, fix) ->
                        Text(
                            text = message,
                            maxLines = 2,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.clickable(enabled = fix != null) {
                                fix?.let { intent -> runCatching { context.startActivity(intent) } }
                            },
                        )
                    }
                }
            },
            trailingContent = {
                Switch(checked = loaded.entity.enabled, onCheckedChange = onToggle)
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        )
    }
}

internal fun oneLineTriggerSummary(def: WorkflowDefinition): String = when (val t = def.trigger) {
    is TriggerSpec.TimeCron ->
        if (!t.timeOfDay.isNullOrBlank()) "every ${t.timeOfDay}" else "schedule"
    is TriggerSpec.WifiConnected -> "WiFi connects" + (t.ssid?.let { " to $it" }.orEmpty())
    is TriggerSpec.WifiDisconnected -> "WiFi disconnects" + (t.ssid?.let { " from $it" }.orEmpty())
    is TriggerSpec.BluetoothDeviceConnected -> "Bluetooth connects"
    is TriggerSpec.BluetoothDeviceDisconnected -> "Bluetooth disconnects"
    is TriggerSpec.HeadphonesPlugged -> "headphones plugged"
    is TriggerSpec.HeadphonesUnplugged -> "headphones unplugged"
    is TriggerSpec.PowerConnected -> "power connected"
    is TriggerSpec.PowerDisconnected -> "power disconnected"
    is TriggerSpec.BatteryBelow -> "battery < ${t.thresholdPercent}%"
    is TriggerSpec.BatteryAbove -> "battery > ${t.thresholdPercent}%"
    is TriggerSpec.GeofenceEnter -> "you arrive at ${t.label ?: "a place"}"
    is TriggerSpec.GeofenceExit -> "you leave ${t.label ?: "a place"}"
    is TriggerSpec.AppLaunched -> "${t.packageName} launches"
    is TriggerSpec.AppClosed -> "${t.packageName} closes"
    is TriggerSpec.NotificationReceived -> "notification${t.packageName?.let { " from $it" } ?: ""}${if (!t.llmCondition.isNullOrBlank()) " · smart filter" else ""}"
    is TriggerSpec.BootCompleted -> "device boots"
    is TriggerSpec.ScreenOn -> "screen on"
    is TriggerSpec.ScreenOff -> "screen off"
    is TriggerSpec.ScreenUnlocked -> "device unlocked"
    is TriggerSpec.CalendarEventSoon -> "event within ${t.minutesBefore} min"
    is TriggerSpec.Manual -> "manual run only"
    is TriggerSpec.WebWatch -> "watching ${t.url.removePrefix("https://").take(40)}"
}

@Composable
internal fun relativeStrings(): RelativeTimeStrings = RelativeTimeStrings(
    justNow = stringResource(R.string.relative_time_just_now),
    secondsAgo = stringResource(R.string.relative_time_seconds_ago),
    minutesAgo = stringResource(R.string.relative_time_minutes_ago),
    hoursAgo = stringResource(R.string.relative_time_hours_ago),
    daysAgo = stringResource(R.string.relative_time_days_ago),
)

/**
 * A [State<Long>] of the current wall-clock millis, refreshed every 30s while the calling
 * Composable is in the composition. Used to keep "ran 2m ago" subtitles fresh without
 * fully re-deriving every recomposition. The audit found the old `remember { now }` pattern
 * silently froze the relative-time at the moment the row first composed.
 */
@Composable
internal fun rememberTickingNowMs(): State<Long> {
    val state = remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            state.longValue = System.currentTimeMillis()
            delay(30_000L)
        }
    }
    return state
}

package me.rerere.rikkahub.ui.pages.setting.scheduledjobs

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Checkbox
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDialog
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.platform.LocalContext
import android.text.format.DateFormat
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppCardRow
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.EmptyState
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.RelativeTimeStrings
import me.rerere.rikkahub.utils.formatRelativeAgo
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.Switch
import android.content.Intent
import androidx.core.net.toUri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import me.rerere.rikkahub.service.ExactAlarmScheduler
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType

@Composable
fun ScheduledJobsScreen(vm: ScheduledJobsViewModel = koinViewModel()) {
    val nav = LocalNavController.current
    val jobs by vm.jobs.collectAsStateWithLifecycle()
    val lastFiredAt by vm.lastFiredAt.collectAsStateWithLifecycle()
    val notifyOnSuccess by vm.notifyOnSuccess.collectAsStateWithLifecycle()
    var showHowItWorks by remember { mutableStateOf(false) }
    var showBriefDialog by remember { mutableStateOf(false) }
    var showBriefTimePicker by remember { mutableStateOf(false) }
    var briefHour by remember { mutableIntStateOf(8) }
    var briefMinute by remember { mutableIntStateOf(0) }
    var briefCity by remember { mutableStateOf("") }
    // The research-digest preset's dialog state.
    var showDigestDialog by remember { mutableStateOf(false) }
    var showDigestTimePicker by remember { mutableStateOf(false) }
    var digestHour by remember { mutableIntStateOf(9) }
    var digestMinute by remember { mutableIntStateOf(0) }
    var digestTopic by remember { mutableStateOf("") }
    var briefEnableCalendar by remember { mutableStateOf(true) }
    var briefEnableWeather by remember { mutableStateOf(true) }
    // Localized at creation time so the stored job row reads in the user's language (UI-04).
    val briefJobName = stringResource(R.string.scheduled_jobs_brief_card_title)
    val digestJobName = stringResource(R.string.scheduled_jobs_digest_card_title)

    if (showHowItWorks) {
        AlertDialog(
            onDismissRequest = { showHowItWorks = false },
            title = { Text(stringResource(R.string.setting_page_scheduled_jobs_how_it_works_title)) },
            text = { Text(stringResource(R.string.setting_page_scheduled_jobs_how_it_works_body)) },
            confirmButton = {
                AppPrimaryButton(onClick = { showHowItWorks = false }) {
                    Text(stringResource(R.string.setting_page_scheduled_jobs_how_it_works_dismiss))
                }
            },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
        )
    }

    // Brief round — the Daily brief preset: time, optional city, tool enablement. Creates
    // one stable-id LLM job; the existing notification/deep-link/reply machinery delivers it.
    if (showBriefDialog) {
        AlertDialog(
            onDismissRequest = { showBriefDialog = false },
            title = { Text(stringResource(R.string.scheduled_jobs_brief_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.scheduled_jobs_brief_time_label))
                        AppQuietButton(onClick = { showBriefTimePicker = true }, accent = true) {
                            Text("%02d:%02d".format(briefHour, briefMinute))
                        }
                    }
                    AppTextField(
                        value = briefCity,
                        onValueChange = { briefCity = it },
                        labelText = stringResource(R.string.scheduled_jobs_brief_city_label),
                        placeholder = { Text(stringResource(R.string.scheduled_jobs_brief_city_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = briefEnableCalendar, onCheckedChange = { briefEnableCalendar = it })
                        Text(stringResource(R.string.scheduled_jobs_brief_enable_calendar))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = briefEnableWeather, onCheckedChange = { briefEnableWeather = it })
                        Text(stringResource(R.string.scheduled_jobs_brief_enable_weather))
                    }
                }
            },
            confirmButton = {
                AppPrimaryButton(onClick = {
                    showBriefDialog = false
                    vm.createDailyBrief(briefHour, briefMinute, briefCity, briefEnableCalendar, briefEnableWeather, briefJobName)
                }) {
                    Text(stringResource(R.string.scheduled_jobs_brief_create))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { showBriefDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
        )
    }
    // The research-digest preset: standing topic + time.
    if (showDigestDialog) {
        AlertDialog(
            onDismissRequest = { showDigestDialog = false },
            title = { Text(stringResource(R.string.scheduled_jobs_digest_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.scheduled_jobs_digest_time_label))
                        AppQuietButton(onClick = { showDigestTimePicker = true }, accent = true) {
                            Text("%02d:%02d".format(digestHour, digestMinute))
                        }
                    }
                    AppTextField(
                        value = digestTopic,
                        onValueChange = { digestTopic = it },
                        labelText = stringResource(R.string.scheduled_jobs_digest_topic_label),
                        placeholder = { Text(stringResource(R.string.scheduled_jobs_digest_topic_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                AppPrimaryButton(
                    enabled = digestTopic.isNotBlank(),
                    onClick = {
                        showDigestDialog = false
                        vm.createResearchDigest(
                            digestHour,
                            digestMinute,
                            digestTopic,
                            digestJobName,
                        )
                    },
                ) {
                    Text(stringResource(R.string.scheduled_jobs_digest_create))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { showDigestDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
        )
    }
    if (showDigestTimePicker) {
        val digestTimeState = rememberTimePickerState(
            initialHour = digestHour,
            initialMinute = digestMinute,
            is24Hour = DateFormat.is24HourFormat(LocalContext.current),
        )
        TimePickerDialog(
            onDismissRequest = { showDigestTimePicker = false },
            confirmButton = {
                AppPrimaryButton(onClick = {
                    digestHour = digestTimeState.hour
                    digestMinute = digestTimeState.minute
                    showDigestTimePicker = false
                }) {
                    Text(stringResource(R.string.save))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { showDigestTimePicker = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
            title = { Text(stringResource(R.string.scheduled_jobs_digest_time_label)) },
            containerColor = MaterialTheme.appSurfaces.card,
        ) {
            TimePicker(state = digestTimeState)
        }
    }
    if (showBriefTimePicker) {
        val timeState = rememberTimePickerState(
            initialHour = briefHour,
            initialMinute = briefMinute,
            is24Hour = DateFormat.is24HourFormat(LocalContext.current),
        )
        TimePickerDialog(
            onDismissRequest = { showBriefTimePicker = false },
            confirmButton = {
                AppPrimaryButton(onClick = {
                    briefHour = timeState.hour
                    briefMinute = timeState.minute
                    showBriefTimePicker = false
                }) {
                    Text(stringResource(R.string.save))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { showBriefTimePicker = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
            title = { Text(stringResource(R.string.scheduled_jobs_brief_time_label)) },
            containerColor = MaterialTheme.appSurfaces.card,
        ) {
            TimePicker(state = timeState)
        }
    }

    AppPage(title = stringResource(R.string.setting_page_scheduled_jobs)) { padding ->
        // One list for the settings, the presets and the jobs, so the large title collapses as
        // the page scrolls and the jobs are never squeezed under the fixed rows.
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                AppCard(contentPadding = PaddingValues(0.dp)) {
                    NotifyOnSuccessRow(
                        checked = notifyOnSuccess,
                        onCheckedChange = vm::setNotifyOnSuccess,
                    )
                    RowHairline()
                    // Global pause: one place to stop every automation for a while.
                    val pausedUntil by vm.automationsPausedUntil.collectAsStateWithLifecycle()
                    PauseAutomationsRow(
                        pausedUntilMs = pausedUntil,
                        onSetPause = vm::setAutomationsPausedUntil,
                    )
                    RowHairline()
                    val dailyLimit by vm.headlessMaxRunsPerDay.collectAsStateWithLifecycle()
                    DailyRunLimitRow(limit = dailyLimit, onSetLimit = vm::setHeadlessMaxRunsPerDay)
                    ExactAlarmPermissionRow()
                }
            }
            item {
                AppCard(contentPadding = PaddingValues(0.dp)) {
                    DailyBriefStarterRow(onClick = { showBriefDialog = true })
                    RowHairline()
                    ResearchDigestStarterRow(onClick = { showDigestDialog = true })
                }
            }
            if (jobs.isEmpty()) {
                item {
                    EmptyState(
                        icon = HugeIcons.Clock02,
                        text = stringResource(R.string.setting_page_scheduled_jobs_empty),
                    )
                }
            } else {
                items(jobs, key = { it.id }) { job ->
                    ScheduledJobRow(
                        job = job,
                        lastFiredAtMs = lastFiredMs(job, lastFiredAt[job.id]),
                        onToggle = { enabled -> vm.setEnabled(job.id, enabled) },
                        onTap = { nav.navigate(Screen.ScheduledJobDetail(job.id)) },
                    )
                }
                item {
                    AppQuietButton(
                        onClick = { showHowItWorks = true },
                        modifier = Modifier.padding(vertical = 8.dp),
                    ) {
                        Text(stringResource(R.string.setting_page_scheduled_jobs_how_it_works))
                    }
                }
            }
        }
    }
}

/** The hairline between two rows of one card, as AppCardGroup draws it. */
@Composable
private fun RowHairline() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 16.dp),
        thickness = Dp.Hairline,
        color = MaterialTheme.appSurfaces.hairline,
    )
}

/** A free-form row on a card: the card's colour shows through, as in AppCardGroup's item(). */
@Composable
private fun cardRowColors(): ListItemColors = ListItemDefaults.colors(containerColor = Color.Transparent)

/**
 * Delivery switch for finished jobs: a success notification with a result preview and an
 * inline Reply action (the reply lands in the job's conversation). Default ON; stored as
 * `cronNotifyOnSuccess` (a missing key reads as ON).
 */
/**
 * Global pause row: tap to pause for an hour / until tomorrow 9:00, or
 * resume. Fires scheduled during the pause land right after it lifts (cron and once alike).
 */
@Composable
private fun PauseAutomationsRow(
    pausedUntilMs: Long,
    onSetPause: (Long) -> Unit,
) {
    val nowMs by rememberTickingNowMs()
    val paused = pausedUntilMs > nowMs
    var showPauseDialog by remember { mutableStateOf(false) }
    ListItem(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = stringResource(R.string.scheduled_jobs_pause_title)) {
                showPauseDialog = true
            },
        headlineContent = { Text(stringResource(R.string.scheduled_jobs_pause_title)) },
        supportingContent = {
            if (paused) {
                val until = java.time.Instant.ofEpochMilli(pausedUntilMs)
                    .atZone(java.time.ZoneId.systemDefault())
                    .format(java.time.format.DateTimeFormatter.ofPattern("MMM d, HH:mm"))
                Text(stringResource(R.string.scheduled_jobs_pause_active, until))
            } else {
                Text(stringResource(R.string.scheduled_jobs_pause_idle))
            }
        },
        colors = cardRowColors(),
    )
    if (showPauseDialog) {
        AlertDialog(
            onDismissRequest = { showPauseDialog = false },
            title = { Text(stringResource(R.string.scheduled_jobs_pause_title)) },
            text = {
                // The three choices are the dialog's actions, so each keeps the soft accent.
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    AppQuietButton(accent = true, onClick = {
                        onSetPause(System.currentTimeMillis() + 60L * 60 * 1000)
                        showPauseDialog = false
                    }) { Text(stringResource(R.string.scheduled_jobs_pause_1h)) }
                    AppQuietButton(accent = true, onClick = {
                        val tomorrow = java.time.LocalDate.now()
                            .plusDays(1)
                            .atTime(9, 0)
                            .atZone(java.time.ZoneId.systemDefault())
                            .toInstant()
                            .toEpochMilli()
                        onSetPause(tomorrow)
                        showPauseDialog = false
                    }) { Text(stringResource(R.string.scheduled_jobs_pause_tomorrow)) }
                    AppQuietButton(accent = true, onClick = {
                        onSetPause(0L)
                        showPauseDialog = false
                    }) { Text(stringResource(R.string.scheduled_jobs_pause_resume)) }
                }
            },
            confirmButton = {},
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
        )
    }
}

/**
 * One-time jobs also arm an exact alarm. From Android 12 that needs a permission the user grants
 * in system settings (Android 14 no longer grants it up front); without it a one-time job falls
 * back to the inexact WorkManager request, which Doze can push back by hours. Shown only while
 * the permission is missing, re-checked whenever the screen comes back from settings.
 */
@Composable
private fun ExactAlarmPermissionRow() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumeTick by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val allowed = remember(resumeTick) { ExactAlarmScheduler.canScheduleExactAlarms(context) }
    if (allowed) return
    // The last row of its card, so it brings its own hairline above it.
    RowHairline()
    ListItem(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                runCatching {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            "package:${context.packageName}".toUri(),
                        ),
                    )
                }.onFailure { android.util.Log.w("ScheduledJobs", "exact alarm settings screen unavailable", it) }
            },
        headlineContent = { Text(stringResource(R.string.scheduled_jobs_exact_alarm_title)) },
        supportingContent = { Text(stringResource(R.string.scheduled_jobs_exact_alarm_desc)) },
        colors = cardRowColors(),
    )
}

/**
 * The global daily cap on background runs, scheduled jobs and workflows together. A run over the
 * cap is recorded as skipped and the schedule moves on; runs the user starts always go ahead.
 */
@Composable
private fun DailyRunLimitRow(limit: Int, onSetLimit: (Int) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    ListItem(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = stringResource(R.string.scheduled_jobs_daily_limit_title)) { editing = true },
        headlineContent = { Text(stringResource(R.string.scheduled_jobs_daily_limit_title)) },
        supportingContent = {
            Text(
                if (limit > 0) stringResource(R.string.scheduled_jobs_daily_limit_value, limit)
                else stringResource(R.string.scheduled_jobs_daily_limit_off),
            )
        },
        colors = cardRowColors(),
    )
    if (editing) {
        var text by remember { mutableStateOf(limit.toString()) }
        val parsed = text.trim().toIntOrNull()?.takeIf { it in 0..MAX_HEADLESS_RUNS_PER_DAY }
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text(stringResource(R.string.scheduled_jobs_daily_limit_title)) },
            text = {
                AppTextField(
                    value = text,
                    onValueChange = { text = it.filter(Char::isDigit).take(5) },
                    labelText = stringResource(R.string.scheduled_jobs_daily_limit_hint),
                    singleLine = true,
                    isError = parsed == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            },
            confirmButton = {
                AppPrimaryButton(
                    enabled = parsed != null,
                    onClick = {
                        parsed?.let(onSetLimit)
                        editing = false
                    },
                ) { Text(stringResource(R.string.save)) }
            },
            dismissButton = {
                AppQuietButton(onClick = { editing = false }) { Text(stringResource(R.string.cancel)) }
            },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
        )
    }
}

@Composable
private fun NotifyOnSuccessRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    AppCardRow(
        title = stringResource(R.string.setting_page_scheduled_jobs_notify_label),
        subtitle = stringResource(R.string.setting_page_scheduled_jobs_notify_desc),
        checked = checked,
        onCheckedChange = onCheckedChange,
    )
}

/** [lastFiredAtMs] counts a manual run too, which never moves the job's own lastRunAtMs. */
@Composable
private fun ScheduledJobRow(
    job: ScheduledJobEntity,
    lastFiredAtMs: Long?,
    onToggle: (Boolean) -> Unit,
    onTap: () -> Unit,
) {
    val rel = relativeStrings()
    val nowMs by rememberTickingNowMs()
    val schedule = summariseSchedule(job)
    val statusLine: String = when (lastFiredAtMs) {
        null -> stringResource(R.string.setting_page_scheduled_jobs_subtitle_never_run)
        else -> {
            val ago = formatRelativeAgo(lastFiredAtMs, nowMs, rel)
            stringResource(R.string.setting_page_scheduled_jobs_subtitle_ran, ago)
        }
    }
    // The row keeps its own click (and its "Edit" label); the card only frames it.
    AppCard(contentPadding = PaddingValues(0.dp)) {
        ListItem(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClickLabel = stringResource(R.string.edit)) { onTap() },
            headlineContent = { Text(job.name) },
            supportingContent = {
                // The row answers "when does this run next?" without opening it.
                val nextRunLine = job.nextRunAtMs
                    ?.takeIf { job.enabled }
                    ?.let { nextMs ->
                        java.time.Instant.ofEpochMilli(nextMs)
                            .atZone(java.time.ZoneId.systemDefault())
                            .format(java.time.format.DateTimeFormatter.ofPattern("MMM d, HH:mm"))
                    }
                Text(
                    text = listOfNotNull(
                        stringResource(R.string.setting_page_scheduled_jobs_subtitle_when, schedule),
                        statusLine,
                        nextRunLine?.let { stringResource(R.string.setting_page_scheduled_jobs_next_run, it) },
                    ).joinToString("\n"),
                    maxLines = 3,
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            trailingContent = {
                Switch(
                    checked = job.enabled,
                    onCheckedChange = onToggle,
                    modifier = Modifier.semantics {
                        contentDescription = job.name
                    }
                )
            },
            colors = cardRowColors(),
        )
    }
}

@Composable
internal fun relativeStrings(): RelativeTimeStrings = RelativeTimeStrings(
    justNow = stringResource(R.string.relative_time_just_now),
    secondsAgo = stringResource(R.string.relative_time_seconds_ago),
    minutesAgo = stringResource(R.string.relative_time_minutes_ago),
    hoursAgo = stringResource(R.string.relative_time_hours_ago),
    daysAgo = stringResource(R.string.relative_time_days_ago),
)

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

/** Brief round — entry point for the Daily brief preset dialog. */
@Composable
private fun DailyBriefStarterRow(onClick: () -> Unit) {
    ListItem(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        headlineContent = { Text(stringResource(R.string.scheduled_jobs_brief_card_title)) },
        supportingContent = { Text(stringResource(R.string.scheduled_jobs_brief_card_desc)) },
        trailingContent = {
            AppQuietButton(onClick = onClick, accent = true) {
                Text(stringResource(R.string.scheduled_jobs_brief_setup))
            }
        },
        colors = cardRowColors(),
    )
}

/** The research-digest preset starter row. */
@Composable
private fun ResearchDigestStarterRow(onClick: () -> Unit) {
    ListItem(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        headlineContent = { Text(stringResource(R.string.scheduled_jobs_digest_card_title)) },
        supportingContent = { Text(stringResource(R.string.scheduled_jobs_digest_card_desc)) },
        trailingContent = {
            AppQuietButton(onClick = onClick, accent = true) {
                Text(stringResource(R.string.scheduled_jobs_digest_setup))
            }
        },
        colors = cardRowColors(),
    )
}

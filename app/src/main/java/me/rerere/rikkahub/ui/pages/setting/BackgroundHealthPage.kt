package me.rerere.rikkahub.ui.pages.setting

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.Application
import android.app.usage.UsageStatsManager
import android.content.Intent
import androidx.core.net.toUri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.background.BACKGROUND_WINDOW_MS
import me.rerere.rikkahub.data.background.JobTiming
import me.rerere.rikkahub.data.background.StandbyBucket
import me.rerere.rikkahub.data.background.jobTimings
import me.rerere.rikkahub.data.db.dao.ScheduledJobRunDao
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel

/** What the phone allows Axon to do in the background. */
data class PhoneBackgroundState(
    val batteryExempt: Boolean,
    val bucket: StandbyBucket,
    /** Null below Android 9, where the switch does not exist. */
    val backgroundRestricted: Boolean?,
    /** Null below Android 12, where exact alarms need no permission. */
    val exactAlarms: Boolean?,
    val samsung: Boolean,
)

data class BackgroundHealthState(
    val phone: PhoneBackgroundState,
    val jobs: List<Pair<String, JobTiming>>,
)

class BackgroundHealthVM(
    private val app: Application,
    private val runs: ScheduledJobRunDao,
    private val jobs: ScheduledJobRepository,
) : ViewModel() {
    private val _state = MutableStateFlow<BackgroundHealthState?>(null)
    val state: StateFlow<BackgroundHealthState?> = _state.asStateFlow()

    /** Reads it all again; the page calls it on every resume (after a trip to system settings). */
    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val names = runCatching { jobs.getAll().associate { it.id to it.name } }
                .onFailure { Log.w(TAG, "job names failed", it) }
                .getOrDefault(emptyMap())
            val timings = runCatching { jobTimings(runs.recentAll(RUN_LIMIT), now - BACKGROUND_WINDOW_MS) }
                .onFailure { Log.w(TAG, "job runs failed", it) }
                .getOrDefault(emptyList())
            _state.value = BackgroundHealthState(
                phone = readPhone(),
                jobs = timings.map { (names[it.jobId] ?: it.jobId) to it },
            )
        }
    }

    private fun readPhone(): PhoneBackgroundState {
        val power = app.getSystemService(PowerManager::class.java)
        val usage = app.getSystemService(UsageStatsManager::class.java)
        val activity = app.getSystemService(ActivityManager::class.java)
        val alarms = app.getSystemService(AlarmManager::class.java)
        return PhoneBackgroundState(
            batteryExempt = power?.isIgnoringBatteryOptimizations(app.packageName) == true,
            bucket = StandbyBucket.fromBucket(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) usage?.appStandbyBucket else null,
            ),
            backgroundRestricted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) activity?.isBackgroundRestricted else null,
            exactAlarms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) alarms?.canScheduleExactAlarms() else null,
            samsung = Build.MANUFACTURER.equals("samsung", ignoreCase = true),
        )
    }

    private companion object {
        const val TAG = "BackgroundHealthVM"
        const val RUN_LIMIT = 1_000
    }
}

/** Late or missed scheduled jobs this week, and the phone settings behind them. */
// The direct "stop optimizing Axon" request is a Play policy matter; Axon is sideloaded, and the
// Doctor, Telegram and permission pages already ask the same way.
@android.annotation.SuppressLint("BatteryLife")
@Composable
fun BackgroundHealthPage(vm: BackgroundHealthVM = koinViewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refresh() }

    val packageUri = "package:${context.packageName}".toUri()
    val appDetails = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)

    // Some phones lack a settings screen: fall back to the app's own settings page.
    fun open(intent: Intent) {
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure {
                Log.w("BackgroundHealth", "settings screen missing, opening app details", it)
                runCatching { context.startActivity(Intent(appDetails).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { e -> Log.w("BackgroundHealth", "app details missing", e) }
            }
    }
    val okLabel = stringResource(R.string.bg_health_status_ok)
    val checkLabel = stringResource(R.string.bg_health_status_check)

    AppPage(title = stringResource(R.string.bg_health_title)) { padding ->
        val current = state ?: return@AppPage
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "phone") {
                val phone = current.phone
                val batteryTitle = stringResource(R.string.bg_health_battery)
                val batteryText = stringResource(if (phone.batteryExempt) R.string.bg_health_battery_ok else R.string.bg_health_battery_bad)
                val bucketTitle = stringResource(R.string.bg_health_bucket)
                val bucketText = stringResource(R.string.bg_health_bucket_desc, bucketLabel(phone.bucket))
                val backgroundTitle = stringResource(R.string.bg_health_background)
                val backgroundText = stringResource(
                    if (phone.backgroundRestricted == true) R.string.bg_health_background_bad else R.string.bg_health_background_ok,
                )
                val alarmsTitle = stringResource(R.string.bg_health_alarms)
                val alarmsText = stringResource(if (phone.exactAlarms == false) R.string.bg_health_alarms_bad else R.string.bg_health_alarms_ok)
                val samsungTitle = stringResource(R.string.bg_health_samsung)
                val samsungText = stringResource(R.string.bg_health_samsung_desc)
                AppCardGroup(title = stringResource(R.string.bg_health_phone)) {
                    row(
                        title = batteryTitle,
                        subtitle = batteryText,
                        status = if (phone.batteryExempt) okLabel else checkLabel,
                        onClick = {
                            open(
                                if (phone.batteryExempt) {
                                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                } else {
                                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri)
                                },
                            )
                        },
                    )
                    row(
                        title = bucketTitle,
                        subtitle = bucketText,
                        status = if (phone.bucket.healthy || phone.bucket == StandbyBucket.UNKNOWN) okLabel else checkLabel,
                    )
                    if (phone.backgroundRestricted != null) {
                        row(
                            title = backgroundTitle,
                            subtitle = backgroundText,
                            status = if (phone.backgroundRestricted) checkLabel else okLabel,
                            onClick = { open(appDetails) },
                        )
                    }
                    if (phone.exactAlarms != null) {
                        row(
                            title = alarmsTitle,
                            subtitle = alarmsText,
                            status = if (phone.exactAlarms) okLabel else checkLabel,
                            onClick = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    open(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, packageUri))
                                }
                            },
                        )
                    }
                    if (phone.samsung) {
                        row(title = samsungTitle, subtitle = samsungText, onClick = { open(appDetails) })
                    }
                }
            }
            item(key = "jobs") {
                val noneText = stringResource(R.string.bg_health_jobs_none)
                val totalRuns = current.jobs.sumOf { it.second.runs }
                val summary = stringResource(
                    R.string.bg_health_jobs_summary,
                    totalRuns.toString(),
                    current.jobs.sumOf { it.second.late }.toString(),
                    current.jobs.sumOf { it.second.missed }.toString(),
                )
                val lines = current.jobs.map { (name, timing) ->
                    Triple(
                        name,
                        stringResource(
                            R.string.bg_health_job_line,
                            minutesLabel(timing.medianLateMs),
                            minutesLabel(timing.worstLateMs),
                            timing.missed.toString(),
                        ),
                        timing.late + timing.missed > 0,
                    )
                }
                AppCardGroup(title = stringResource(R.string.bg_health_jobs)) {
                    if (current.jobs.isEmpty()) {
                        row(title = noneText)
                    } else {
                        row(title = summary)
                        lines.forEach { (name, line, bad) ->
                            row(title = name, subtitle = line, status = if (bad) checkLabel else okLabel)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun bucketLabel(bucket: StandbyBucket): String = stringResource(
    when (bucket) {
        StandbyBucket.ACTIVE -> R.string.bg_bucket_active
        StandbyBucket.WORKING_SET -> R.string.bg_bucket_working
        StandbyBucket.FREQUENT -> R.string.bg_bucket_frequent
        StandbyBucket.RARE -> R.string.bg_bucket_rare
        StandbyBucket.RESTRICTED -> R.string.bg_bucket_restricted
        StandbyBucket.UNKNOWN -> R.string.bg_bucket_unknown
    },
)

@Composable
private fun minutesLabel(ms: Long): String {
    val minutes = ms / 60_000L
    return if (minutes < 1) stringResource(R.string.bg_health_under_minute) else stringResource(R.string.bg_health_minutes, minutes.toString())
}

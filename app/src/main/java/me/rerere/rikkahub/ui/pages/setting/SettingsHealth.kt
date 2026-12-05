package me.rerere.rikkahub.ui.pages.setting

import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.map
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpStatus
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import org.koin.compose.koinInject

/** A page with something wrong, and the line its row shows instead of its status. */
internal enum class SettingsAlert(val route: Screen) {
    Termux(Screen.SettingTermux),
    Accessibility(Screen.SettingAccessibility),
    Shizuku(Screen.SettingShizuku),
    Mcp(Screen.SettingMcp),
    Backup(Screen.Backup),
    Battery(Screen.BackgroundHealth),
}

/** What the cheap checks found, as plain facts (see [settingsAlerts]). */
internal data class SettingsHealthFacts(
    val termuxToolsOn: Boolean,
    val termuxReady: Boolean,
    val screenToolsOn: Boolean,
    val accessibilityOn: Boolean,
    val shizukuToolsOn: Boolean,
    val shizukuRunning: Boolean,
    val mcpFailed: Boolean,
    val safeBackupOn: Boolean,
    val safeBackupError: Boolean,
    val backupDaysAgo: Int?,
    val jobsOn: Boolean,
    val batteryExempt: Boolean,
)

/** Backups older than this many days get the row's attention. */
internal const val BACKUP_ALERT_DAYS = 3

/** Which pages need a look: a feature in use that cannot work, or a backup going stale. */
internal fun settingsAlerts(f: SettingsHealthFacts): Set<SettingsAlert> = buildSet {
    if (f.termuxToolsOn && !f.termuxReady) add(SettingsAlert.Termux)
    if (f.screenToolsOn && !f.accessibilityOn) add(SettingsAlert.Accessibility)
    if (f.shizukuToolsOn && !f.shizukuRunning) add(SettingsAlert.Shizuku)
    if (f.mcpFailed) add(SettingsAlert.Mcp)
    if (f.safeBackupOn && (f.safeBackupError || (f.backupDaysAgo ?: Int.MAX_VALUE) >= BACKUP_ALERT_DAYS)) add(SettingsAlert.Backup)
    if (f.jobsOn && !f.batteryExempt) add(SettingsAlert.Battery)
}

private fun termuxReady(context: Context): Boolean {
    val installed = runCatching { context.packageManager.getPackageInfo("com.termux", 0) }
        .onFailure { Log.d("SettingsHealth", "termux not installed") }
        .isSuccess
    val allowed = ContextCompat.checkSelfPermission(context, "com.termux.permission.RUN_COMMAND") ==
        PackageManager.PERMISSION_GRANTED
    return installed && allowed
}

/** The pages that need a look now, with the line each row shows. Cheap, local checks only. */
@Composable
internal fun rememberSettingsAlerts(settings: Settings): Map<Screen, String> {
    val context = LocalContext.current
    val tools = remember(settings.assistants) { settings.assistants.flatMap { it.localTools }.toSet() }
    val mcpStatuses by koinInject<McpManager>().syncingStatus.collectAsStateWithLifecycle()
    val jobs = koinInject<ScheduledJobRepository>()
    val jobsOn by remember(jobs) { jobs.observeAll().map { all -> all.any { it.enabled } } }
        .collectAsStateWithLifecycle(initialValue = false)
    val last = maxOf(settings.backupReminderConfig.lastBackupTime, settings.safeBackupLastSuccessAt)
    val facts = SettingsHealthFacts(
        termuxToolsOn = LocalToolOption.Termux in tools,
        termuxReady = remember(tools) { LocalToolOption.Termux !in tools || termuxReady(context) },
        screenToolsOn = LocalToolOption.ScreenAutomation in tools,
        accessibilityOn = me.rerere.rikkahub.service.RikkaAccessibilityService.instance != null,
        shizukuToolsOn = LocalToolOption.Shizuku in tools,
        shizukuRunning = LocalToolOption.Shizuku !in tools || me.rerere.rikkahub.shizuku.ShizukuManager.isBinderAlive(),
        mcpFailed = mcpStatuses.values.any { it is McpStatus.Error },
        safeBackupOn = settings.safeBackupEnabled,
        safeBackupError = settings.safeBackupLastError.isNotBlank(),
        backupDaysAgo = if (last <= 0L) null else ((System.currentTimeMillis() - last) / 86_400_000L).toInt(),
        jobsOn = jobsOn,
        batteryExempt = remember { context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true },
    )
    val alerts = settingsAlerts(facts)
    return alerts.associate { alert ->
        alert.route to stringResource(
            when (alert) {
                SettingsAlert.Termux -> R.string.settings_alert_termux
                SettingsAlert.Accessibility -> R.string.settings_alert_accessibility
                SettingsAlert.Shizuku -> R.string.settings_alert_shizuku
                SettingsAlert.Mcp -> R.string.settings_alert_mcp
                SettingsAlert.Backup -> if (facts.safeBackupError) R.string.settings_alert_backup_failed else R.string.settings_alert_backup_old
                SettingsAlert.Battery -> R.string.settings_alert_battery
            },
        )
    }
}

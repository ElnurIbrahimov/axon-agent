package me.rerere.rikkahub.ui.pages.setting

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.flow.map
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpStatus
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import me.rerere.rikkahub.ui.theme.themeAvailability
import org.koin.compose.koinInject

sealed interface BackupAge {
    data object Off : BackupAge
    data object Today : BackupAge
    data class DaysAgo(val days: Int) : BackupAge
}

/** How long ago the newest backup (a manual export or the daily safe backup) finished. */
internal fun backupAge(lastBackupAt: Long, today: LocalDate, zone: ZoneId): BackupAge {
    if (lastBackupAt <= 0L) return BackupAge.Off
    val day = Instant.ofEpochMilli(lastBackupAt).atZone(zone).toLocalDate()
    val days = ChronoUnit.DAYS.between(day, today).toInt()
    return if (days <= 0) BackupAge.Today else BackupAge.DaysAgo(days)
}

@StringRes
internal fun presetThemeNameRes(id: String): Int = when (id) {
    "sakura" -> R.string.theme_name_sakura
    "ocean" -> R.string.theme_name_ocean
    "spring" -> R.string.theme_name_spring
    "autumn" -> R.string.theme_name_autumn
    "black" -> R.string.theme_name_black
    "minimal" -> R.string.theme_name_minimal
    "claude" -> R.string.theme_name_claude
    else -> R.string.theme_name_clay
}

@Composable
private fun themeStatusName(settings: Settings): String {
    if (themeAvailability(settings.dynamicColor, Build.VERSION.SDK_INT).active) {
        return stringResource(R.string.setting_page_dynamic_color)
    }
    val custom = settings.customThemes.firstOrNull { it.id == settings.themeId }
    return custom?.name ?: stringResource(presetThemeNameRes(settings.themeId))
}

/**
 * The trailing values for one group's rows, read from flows the app already keeps. Nothing new
 * is queried on the main thread; counting chat files runs on IO inside FilesManager. A group
 * page asks only for the values its own rows show.
 */
@Composable
internal fun rememberSettingsStatuses(group: SettingsGroup, settings: Settings): Map<SettingsStatus, String> {
    val wanted = remember(group) { group.rows.mapNotNull { it.status }.toSet() }
    val result = mutableMapOf<SettingsStatus, String>()
    if (SettingsStatus.ProviderCount in wanted) {
        val providers = settings.providers.size
        result[SettingsStatus.ProviderCount] = pluralStringResource(R.plurals.settings_status_providers, providers, providers)
    }
    if (SettingsStatus.ThemeName in wanted) {
        result[SettingsStatus.ThemeName] = themeStatusName(settings)
    }
    if (SettingsStatus.BackupAge in wanted) {
        val last = maxOf(settings.backupReminderConfig.lastBackupTime, settings.safeBackupLastSuccessAt)
        result[SettingsStatus.BackupAge] = when (val age = backupAge(last, LocalDate.now(), ZoneId.systemDefault())) {
            BackupAge.Off -> stringResource(R.string.settings_status_off)
            BackupAge.Today -> stringResource(R.string.settings_status_today)
            is BackupAge.DaysAgo -> pluralStringResource(R.plurals.settings_status_days_ago, age.days, age.days)
        }
    }
    if (SettingsStatus.EnabledJobs in wanted) {
        val repo = koinInject<ScheduledJobRepository>()
        val enabled by remember(repo) { repo.observeAll().map { jobs -> jobs.count { it.enabled } } }
            .collectAsStateWithLifecycle(initialValue = null)
        enabled?.let { result[SettingsStatus.EnabledJobs] = stringResource(R.string.settings_status_enabled, it) }
    }
    if (SettingsStatus.TelegramState in wanted) {
        val prefs = koinInject<TelegramBotPreferences>()
        val on by remember(prefs) { prefs.flow.map { it.enabled } }.collectAsStateWithLifecycle(initialValue = null)
        on?.let {
            result[SettingsStatus.TelegramState] = stringResource(if (it) R.string.settings_status_on else R.string.settings_status_off)
        }
    }
    if (SettingsStatus.McpConnected in wanted) {
        val statuses by koinInject<McpManager>().syncingStatus.collectAsStateWithLifecycle()
        val connected = statuses.values.count { it is McpStatus.Connected }
        result[SettingsStatus.McpConnected] = pluralStringResource(R.plurals.settings_status_connected, connected, connected)
    }
    if (SettingsStatus.AlwaysAllowedTools in wanted) {
        val prefs = koinInject<ToolApprovalPreferences>()
        val count by remember(prefs) { prefs.alwaysAllowFlow.map { it.size } }.collectAsStateWithLifecycle(initialValue = null)
        count?.let { result[SettingsStatus.AlwaysAllowedTools] = pluralStringResource(R.plurals.settings_status_always_allowed, it, it) }
    }
    if (SettingsStatus.FilesSize in wanted) {
        val files = koinInject<FilesManager>()
        val usage by produceState<Pair<Int, Long>?>(initialValue = null, files) { value = files.countChatFiles() }
        usage?.let { (count, bytes) ->
            result[SettingsStatus.FilesSize] = stringResource(R.string.setting_page_chat_storage_desc, count, bytes / 1024 / 1024.0)
        }
    }
    return result
}

package me.rerere.rikkahub.ui.pages.setting

import androidx.annotation.StringRes
import androidx.compose.ui.graphics.vector.ImageVector
import kotlin.reflect.KClass
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AiCloud
import me.rerere.hugeicons.stroke.Pin
import me.rerere.hugeicons.stroke.AiMagic
import me.rerere.hugeicons.stroke.Alert01
import me.rerere.hugeicons.stroke.Book03
import me.rerere.hugeicons.stroke.Bookshelf01
import me.rerere.hugeicons.stroke.Clapping01
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.Connect
import me.rerere.hugeicons.stroke.Console
import me.rerere.hugeicons.stroke.Database02
import me.rerere.hugeicons.stroke.Developer
import me.rerere.hugeicons.stroke.Earth
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.hugeicons.stroke.HardDrive
import me.rerere.hugeicons.stroke.ImageUpload
import me.rerere.hugeicons.stroke.Internet
import me.rerere.hugeicons.stroke.Key01
import me.rerere.hugeicons.stroke.Mail01
import me.rerere.hugeicons.stroke.McpServer
import me.rerere.hugeicons.stroke.Megaphone01
import me.rerere.hugeicons.stroke.Message01
import me.rerere.hugeicons.stroke.Notification01
import me.rerere.hugeicons.stroke.Package
import me.rerere.hugeicons.stroke.PaintBoard
import me.rerere.hugeicons.stroke.Puzzle
import me.rerere.hugeicons.stroke.Robot01
import me.rerere.hugeicons.stroke.ServerStack01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Shield01
import me.rerere.hugeicons.stroke.SmartPhone01
import me.rerere.hugeicons.stroke.Sun01
import me.rerere.hugeicons.stroke.Telegram
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.MusicNote01
import me.rerere.hugeicons.stroke.Video01
import me.rerere.hugeicons.stroke.Voice
import me.rerere.hugeicons.stroke.Wrench01
import me.rerere.hugeicons.stroke.Zap
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen

enum class SettingsGroupId { Models, ChatAppearance, SearchResearch, Automation, Connections, PrivacySafety, BackupData, About }

/** A trailing value a row shows, read on its group page from flows the app already keeps. */
enum class SettingsStatus { ProviderCount, ThemeName, EnabledJobs, BackupAge, TelegramState, McpConnected, AlwaysAllowedTools, FilesSize }

/** What a row does: open its route, or an inline action that has no page of its own. */
enum class SettingsRowAction { Navigate, ColorMode }

data class SettingsRow(
    @param:StringRes val titleRes: Int,
    @param:StringRes val descriptionRes: Int?,
    val icon: ImageVector,
    val route: Screen?,
    val action: SettingsRowAction = SettingsRowAction.Navigate,
    val status: SettingsStatus? = null,
    /** Terms for what lives below the row ("api key", "webdav"), so the search finds the page. */
    val searchTerms: List<String> = emptyList(),
    val developerOnly: Boolean = false,
    /** Detail pages opened from this row's page, so the tree test can account for them. */
    val children: List<KClass<out Screen>> = emptyList(),
)

data class SettingsGroup(
    val id: SettingsGroupId,
    @param:StringRes val titleRes: Int,
    @param:StringRes val summaryRes: Int,
    val icon: ImageVector,
    /** Index into AppSurfaces.iconTints; the group's rows share it. */
    val tint: Int,
    val rows: List<SettingsRow>,
)

/**
 * The one map of the settings. The home lists the groups, each group page lists its rows, and
 * settingsSearchIndex() is generated from it, so a row added here is drawn and searchable.
 */
val SettingsTree: List<SettingsGroup> by lazy {
    listOf(
        SettingsGroup(
            id = SettingsGroupId.Models,
            titleRes = R.string.setting_group_models,
            summaryRes = R.string.setting_group_models_desc,
            icon = HugeIcons.AiMagic,
            tint = 0,
            rows = listOf(
                SettingsRow(
                    R.string.setting_page_providers, R.string.setting_page_providers_desc, HugeIcons.AiCloud, Screen.SettingProvider,
                    status = SettingsStatus.ProviderCount,
                    searchTerms = listOf("provider", "api key", "base url", "prompt caching", "reasoning", "balance", "fetch models"),
                    children = listOf(Screen.SettingProviderDetail::class),
                ),
                SettingsRow(
                    R.string.setting_model_page_title, R.string.setting_page_default_model_desc, HugeIcons.AiMagic, Screen.SettingModels,
                    // No "embedding model": that picker is on each assistant's Memory page, not here.
                    searchTerms = listOf("default model", "chat model", "fast model", "prompt"),
                ),
                SettingsRow(
                    R.string.setting_page_sub_agents, R.string.setting_page_sub_agents_desc, HugeIcons.Robot01, Screen.SettingSubAgents,
                    // Crew members were sub-agents and teammates before B7: the old words still find them.
                    searchTerms = listOf("crew", "sub-agents", "teammates", "team", "helpers"),
                ),
                SettingsRow(
                    R.string.speech_page_title, R.string.setting_page_tts_service_desc, HugeIcons.Megaphone01, Screen.SettingSpeech,
                    searchTerms = listOf("tts", "asr", "voice", "speech"),
                ),
                SettingsRow(
                    R.string.setting_page_image_gen, R.string.setting_page_image_gen_desc, HugeIcons.Image02, Screen.SettingImageGen,
                    searchTerms = listOf("image", "flux", "ideogram", "recraft", "stability", "fal", "replicate"),
                ),
                SettingsRow(R.string.setting_page_video_gen, R.string.setting_page_video_gen_desc, HugeIcons.Video01, Screen.SettingVideoGen),
                SettingsRow(
                    R.string.setting_page_music_gen, R.string.setting_page_music_gen_desc, HugeIcons.MusicNote01, Screen.SettingMusicGen,
                    searchTerms = listOf("music", "song", "lyria", "elevenlabs", "stable audio"),
                ),
            ),
        ),
        SettingsGroup(
            id = SettingsGroupId.ChatAppearance,
            titleRes = R.string.setting_group_chat_appearance,
            summaryRes = R.string.setting_group_chat_appearance_desc,
            icon = HugeIcons.PaintBoard,
            tint = 4,
            rows = listOf(
                SettingsRow(R.string.setting_page_color_mode, null, HugeIcons.Sun01, route = null, action = SettingsRowAction.ColorMode),
                SettingsRow(
                    R.string.setting_page_preferences_theme, R.string.setting_page_preferences_theme_desc, HugeIcons.PaintBoard,
                    Screen.SettingPreferencesTheme,
                    status = SettingsStatus.ThemeName,
                    searchTerms = listOf("theme", "dark mode", "material you", "colour", "color", "black", "amoled", "wallpaper", "custom theme"),
                    children = listOf(Screen.SettingTheme::class),
                ),
                SettingsRow(
                    R.string.setting_row_chat_display, R.string.setting_page_preferences_ui_desc, HugeIcons.Message01,
                    Screen.SettingPreferencesUI,
                    searchTerms = listOf("ui preferences", "font", "bubble", "code block", "line numbers", "message jumper"),
                ),
                SettingsRow(
                    R.string.setting_row_behaviour, R.string.setting_page_preferences_general_desc, HugeIcons.Settings03,
                    Screen.SettingPreferencesGeneral,
                    searchTerms = listOf("general", "agent limits", "turn budget", "time limit", "max steps", "tool steps"),
                ),
                SettingsRow(
                    R.string.setting_row_app_notifications, R.string.setting_page_preferences_notification_desc,
                    HugeIcons.Notification01, Screen.SettingPreferencesNotification,
                ),
                SettingsRow(R.string.assistant_page_quick_messages, R.string.extensions_page_quick_messages_desc, HugeIcons.Zap, Screen.QuickMessages),
                SettingsRow(R.string.extensions_page_prompts, R.string.extensions_page_prompts_desc, HugeIcons.Book03, Screen.Prompts),
                SettingsRow(R.string.setting_page_assist, R.string.setting_page_assist_desc, HugeIcons.Voice, Screen.SettingAssist),
            ),
        ),
        SettingsGroup(
            id = SettingsGroupId.SearchResearch,
            titleRes = R.string.setting_group_search_research,
            summaryRes = R.string.setting_group_search_research_desc,
            icon = HugeIcons.GlobalSearch,
            tint = 3,
            rows = listOf(
                SettingsRow(
                    R.string.setting_page_search_service, R.string.setting_page_search_service_desc, HugeIcons.GlobalSearch,
                    Screen.SettingSearch,
                    searchTerms = listOf("search service", "brave", "tavily", "searxng", "exa", "bing", "duckduckgo", "domain rules", "engine health"),
                    children = listOf(Screen.SettingSearchDetail::class),
                ),
                SettingsRow(R.string.setting_page_browser, R.string.setting_page_browser_desc, HugeIcons.Earth, Screen.SettingBrowser),
            ),
        ),
        SettingsGroup(
            id = SettingsGroupId.Automation,
            titleRes = R.string.setting_group_automation,
            summaryRes = R.string.setting_group_automation_desc,
            icon = HugeIcons.Clock02,
            tint = 1,
            rows = listOf(
                SettingsRow(
                    R.string.setting_page_scheduled_jobs, R.string.setting_page_scheduled_jobs_desc, HugeIcons.Clock02,
                    Screen.SettingScheduledJobs,
                    status = SettingsStatus.EnabledJobs,
                    searchTerms = listOf("daily limit", "cron"),
                    children = listOf(Screen.ScheduledJobDetail::class),
                ),
                SettingsRow(
                    R.string.setting_page_workflows, R.string.setting_page_workflows_desc, HugeIcons.Connect, Screen.SettingWorkflows,
                    children = listOf(Screen.WorkflowDetail::class),
                ),
                SettingsRow(
                    R.string.extensions_page_agent_skills, R.string.extensions_page_agent_skills_desc, HugeIcons.Puzzle, Screen.Skills,
                    children = listOf(Screen.SkillDetail::class),
                ),
            ),
        ),
        SettingsGroup(
            id = SettingsGroupId.Connections,
            titleRes = R.string.setting_group_connections,
            summaryRes = R.string.setting_group_connections_desc,
            icon = HugeIcons.Connect,
            tint = 5,
            rows = listOf(
                SettingsRow(
                    R.string.setting_page_telegram, R.string.setting_page_telegram_desc, HugeIcons.Telegram, Screen.SettingTelegram,
                    status = SettingsStatus.TelegramState,
                ),
                SettingsRow(
                    R.string.setting_page_mcp, R.string.setting_page_mcp_desc, HugeIcons.McpServer, Screen.SettingMcp,
                    status = SettingsStatus.McpConnected,
                    searchTerms = listOf("mcp server", "tools", "token"),
                    children = listOf(Screen.SettingMcpTelemetry::class),
                ),
                SettingsRow(R.string.setting_page_web_server, R.string.setting_page_web_server_desc, HugeIcons.ServerStack01, Screen.SettingWeb),
                SettingsRow(
                    R.string.setting_page_termux, R.string.setting_page_termux_desc, HugeIcons.Console, Screen.SettingTermux,
                    children = listOf(Screen.TermuxSessions::class, Screen.TermuxSession::class),
                ),
                SettingsRow(R.string.setting_page_shizuku, R.string.setting_page_shizuku_desc, HugeIcons.Package, Screen.SettingShizuku),
                SettingsRow(
                    R.string.setting_page_ssh_hosts, R.string.setting_page_ssh_hosts_desc, HugeIcons.ComputerTerminal01,
                    Screen.SettingSshHosts,
                    searchTerms = listOf("ssh", "server", "password", "private key"),
                ),
                SettingsRow(
                    R.string.setting_page_http_keys, R.string.setting_page_http_keys_desc, HugeIcons.Key01,
                    Screen.SettingHttpKeys,
                    searchTerms = listOf("api key", "token", "web fetch", "header"),
                ),
                SettingsRow(
                    R.string.setting_page_email, R.string.setting_page_email_desc, HugeIcons.Mail01,
                    Screen.SettingEmail,
                    searchTerms = listOf("email", "mail", "imap", "gmail", "inbox", "app password"),
                ),
                SettingsRow(
                    R.string.extensions_page_workspace, R.string.extensions_page_workspace_desc, HugeIcons.Folder01, Screen.Workspaces,
                    children = listOf(Screen.WorkspaceDetail::class, Screen.WorkspaceTerminal::class, Screen.WorkspaceFileEditor::class),
                ),
                SettingsRow(
                    R.string.setting_row_notification_access, R.string.setting_page_notifications_desc, HugeIcons.Alert01,
                    Screen.SettingNotifications,
                ),
                SettingsRow(
                    R.string.setting_row_network_proxy, R.string.setting_page_preferences_network_desc, HugeIcons.Internet,
                    Screen.SettingPreferencesNetwork,
                    searchTerms = listOf("proxy", "network"),
                ),
            ),
        ),
        SettingsGroup(
            id = SettingsGroupId.PrivacySafety,
            titleRes = R.string.setting_group_privacy_safety,
            summaryRes = R.string.setting_group_privacy_safety_desc,
            icon = HugeIcons.Shield01,
            tint = 6,
            rows = listOf(
                SettingsRow(
                    R.string.setting_page_tool_approvals, R.string.setting_page_tool_approvals_desc, HugeIcons.Tick01,
                    Screen.SettingToolApprovals,
                    status = SettingsStatus.AlwaysAllowedTools,
                ),
                SettingsRow(
                    R.string.pins_page_title, R.string.pins_page_desc, HugeIcons.Pin,
                    Screen.SettingPinnedApprovals,
                    searchTerms = listOf("pin", "scheduled job", "away", "unattended"),
                ),
                SettingsRow(R.string.setting_page_permissions, R.string.setting_page_permissions_desc, HugeIcons.Shield01, Screen.SettingPermissions),
                SettingsRow(
                    R.string.setting_page_accessibility, R.string.setting_page_accessibility_desc, HugeIcons.SmartPhone01,
                    Screen.SettingAccessibility,
                ),
            ),
        ),
        SettingsGroup(
            id = SettingsGroupId.BackupData,
            titleRes = R.string.setting_group_backup_data,
            summaryRes = R.string.setting_group_backup_data_desc,
            icon = HugeIcons.Database02,
            tint = 2,
            rows = listOf(
                SettingsRow(
                    R.string.backup_page_title, R.string.setting_page_data_backup_desc, HugeIcons.Database02, Screen.Backup,
                    status = SettingsStatus.BackupAge,
                    searchTerms = listOf("webdav", "s3", "backup", "restore", "snapshot", "safe backup"),
                    children = listOf(Screen.BackupBrowser::class, Screen.BackupWebDav::class, Screen.BackupS3::class),
                ),
                SettingsRow(
                    R.string.setting_page_storage, R.string.setting_page_storage_desc, HugeIcons.HardDrive, Screen.SettingStorage,
                    searchTerms = listOf("vacuum", "cache"),
                ),
                SettingsRow(R.string.setting_files_page_title, null, HugeIcons.ImageUpload, Screen.SettingFiles, status = SettingsStatus.FilesSize),
            ),
        ),
        SettingsGroup(
            id = SettingsGroupId.About,
            titleRes = R.string.setting_page_about,
            summaryRes = R.string.setting_group_about_desc,
            icon = HugeIcons.Clapping01,
            tint = 7,
            rows = listOf(
                SettingsRow(R.string.setting_page_about, R.string.setting_page_about_desc, HugeIcons.Clapping01, Screen.SettingAbout),
                SettingsRow(R.string.setting_page_request_logs, R.string.setting_page_request_logs_desc, HugeIcons.Bookshelf01, Screen.Log),
                SettingsRow(
                    R.string.setting_row_diagnose_fix, R.string.setting_page_doctor_desc, HugeIcons.Wrench01, Screen.SettingDoctor,
                    searchTerms = listOf("doctor"),
                ),
                SettingsRow(
                    R.string.bg_health_title, R.string.bg_health_desc, HugeIcons.Clock02, Screen.BackgroundHealth,
                    searchTerms = listOf("battery", "late", "missed", "standby", "sleeping apps", "exact alarm"),
                ),
                SettingsRow(R.string.accessibility_developer_options, null, HugeIcons.Developer, Screen.Developer, developerOnly = true),
                SettingsRow(R.string.setting_page_debug, null, HugeIcons.Console, Screen.Debug, developerOnly = true),
            ),
        ),
    )
}

package me.rerere.rikkahub.data.datastore

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.IOException
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.ai.metadata.resolveContextLength
import me.rerere.rikkahub.data.datastore.secure.AndroidKeystoreSecretKeyProvider
import me.rerere.rikkahub.data.datastore.secure.PreferencesEncryptionMigrator
import me.rerere.rikkahub.data.datastore.secure.PrefsFileCipher
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.data.datastore.secure.StoreUnavailableException
import me.rerere.rikkahub.data.datastore.secure.encryptedPreferencesDataStore
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.gemini.DENIED_MODEL_IDS
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_COMPRESS_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_OCR_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TITLE_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TRANSLATION_PROMPT
import me.rerere.rikkahub.data.ai.prompts.LEARNING_MODE_PROMPT
import me.rerere.asr.ASRProviderSetting
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV1Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV2Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV3Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV4Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV5Migration
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.QuickMessage
import me.rerere.rikkahub.data.model.Tag
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.data.model.CustomTheme
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.data.model.withAssistantModel
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchServiceOptions
import me.rerere.tts.provider.TTSProviderSetting
import me.rerere.tts.provider.withRetiredModelReplaced
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

enum class AutoCompactionThresholdMode {
    PERCENT,
    TOKENS,
}

/** Default automatic compaction summary target as a percentage of the active context. */
const val DEFAULT_CONTEXT_COMPACTION_TARGET_PERCENT = 1

private const val TAG = "PreferencesStore"

/**
 * Per-entry tolerant decode for a persisted JSON list.
 *
 * A single-shot `decodeFromString<List<T>>` fails the whole list as soon as one entry does not
 * decode (an unknown polymorphic type, an enum value [JsonInstant] has no constant for, a broken
 * field), and the list then read as empty: the next settings write saved it empty, and an empty
 * assistant list came back as the defaults. The first trigger was the never-shipped
 * `"type":"local_llamacpp"` provider seeded into early test installs.
 *
 * Entries that decode are kept; the rest are logged and skipped. [onDropped] runs once when
 * anything was skipped (a value that is not a JSON list at all counts), so the caller can keep
 * the raw value before a write shortens it.
 */
internal fun <T> decodeListTolerant(
    raw: String,
    serializer: KSerializer<T>,
    key: String,
    onDropped: (key: String, raw: String) -> Unit,
): List<T> {
    if (raw.isBlank()) return emptyList()
    val array = runCatching { JsonInstant.parseToJsonElement(raw) as? JsonArray }.getOrNull()
    if (array == null) {
        Log.w(TAG, "Stored $key is not a JSON list; reading it as empty")
        onDropped(key, raw)
        return emptyList()
    }
    var dropped = 0
    val decoded = array.mapNotNull { element ->
        try {
            JsonInstant.decodeFromJsonElement(serializer, element)
        } catch (e: Exception) {
            // SerializationException, or IllegalArgumentException from a field serializer (a bad uuid).
            dropped++
            Log.w(TAG, "Skipping an undecodable $key entry: ${e.message}")
            null
        }
    }
    if (dropped > 0) onDropped(key, raw)
    return decoded
}

/** Reads settings sections: an enum value this build has no constant for, or a null, reads as the field's default. */
private val SectionJson: Json by lazy { Json(from = JsonInstant) { coerceInputValues = true } }

/**
 * Field-tolerant decode for a persisted settings section (display, network, WebDAV, S3, backup
 * reminder). One field that no longer decoded used to reset the whole section to its defaults
 * (nickname, avatar, sync server), and the next settings write saved the reset. Now an unknown
 * enum value or a null reads as that field's default, a field that still fails is dropped on its
 * own, and every readable field is kept. [onDropped] runs when anything was lost, so the caller
 * can keep the raw value before a write replaces it.
 */
internal fun <T> decodeSectionTolerant(
    raw: String,
    serializer: KSerializer<T>,
    default: T,
    key: String,
    onDropped: (key: String, raw: String) -> Unit,
): T {
    try {
        return SectionJson.decodeFromString(serializer, raw)
    } catch (e: IllegalArgumentException) {
        // SerializationException, or a field serializer's IllegalArgumentException.
        Log.w(TAG, "Stored $key does not decode as a whole: ${e.message}")
    }
    onDropped(key, raw)
    val stored = try {
        SectionJson.parseToJsonElement(raw) as? JsonObject
    } catch (e: IllegalArgumentException) {
        Log.w(TAG, "Stored $key is not JSON: ${e.message}")
        null
    } ?: return default
    var kept = SectionJson.encodeToJsonElement(serializer, default) as JsonObject
    for ((name, value) in stored) {
        val candidate = JsonObject(kept + (name to value))
        try {
            SectionJson.decodeFromJsonElement(serializer, candidate)
            kept = candidate
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Dropping the unreadable $key field '$name': ${e.message}")
        }
    }
    return SectionJson.decodeFromJsonElement(serializer, kept)
}

/**
 * `models` transform for the GeminiOAuth normalization branch below: de-duplicate by id, then
 * drop any entry whose modelId is in [DENIED_MODEL_IDS].
 *
 * The fetch-side filter in `GeminiProvider.fetchAvailableModels` only stops
 * `gemini-3.1-pro-high` being re-added; a copy already persisted before that filter existed
 * survives the merge in `mergeCodexModels` untouched. This runs on every settings load, so it
 * evicts the stale entry read-side, without a migration or rewriting the persisted JSON.
 */
private fun dropDeniedGeminiOAuthModels(models: List<Model>): List<Model> =
    models.distinctBy { model -> model.id }.filterNot { model -> model.modelId in DENIED_MODEL_IDS }

/**
 * Loopback-only is the shipped default (see [Settings.webServerLocalhostOnly]). A missing
 * preference key must resolve to `true`, not `false`: the previous `== true` read shadowed
 * the declared default for every install that never touched the toggle, so enabling the web
 * server bound 0.0.0.0 and advertised over mDNS despite the "loopback by default" fix.
 */
internal fun resolveWebServerLocalhostOnly(stored: Boolean?): Boolean = stored ?: true

/**
 * The provider with no trailing slash on its base URL ("https://host/v1/" put a double slash in
 * every request path) and a leading slash on each path joined to it: requests concatenate
 * base URL and path as they are, so "chat/completions", which worked after "https://host/v1/",
 * needs its slash once the base is trimmed. A balance path that is a full URL is left alone.
 * Applied when settings are read, not when they are saved, since trimming on save would make
 * "https://" impossible to type.
 */
internal fun ProviderSetting.withNormalizedEndpoints(): ProviderSetting {
    val normalized = when (this) {
        is ProviderSetting.OpenAI -> copy(
            baseUrl = baseUrl.trimEnd('/'),
            chatCompletionsPath = chatCompletionsPath.withLeadingSlash(),
            responsesPath = responsesPath.withLeadingSlash(),
            balanceOption = balanceOption.copy(apiPath = balanceOption.apiPath.withLeadingSlash()),
        )
        is ProviderSetting.Google -> copy(
            baseUrl = baseUrl.trimEnd('/'),
            balanceOption = balanceOption.copy(apiPath = balanceOption.apiPath.withLeadingSlash()),
        )
        is ProviderSetting.Claude -> copy(
            baseUrl = baseUrl.trimEnd('/'),
            balanceOption = balanceOption.copy(apiPath = balanceOption.apiPath.withLeadingSlash()),
        )
        else -> return this
    }
    return if (normalized == this) this else normalized
}

private fun String.withLeadingSlash(): String =
    if (isBlank() || startsWith('/') || startsWith("http")) this else "/$this"

private val Context.settingsStore by encryptedPreferencesDataStore(
    name = "settings",
    produceMigrations = { context ->
        listOf(
            PreferenceStoreV1Migration(),
            PreferenceStoreV2Migration(),
            PreferenceStoreV3Migration(),
            PreferenceStoreV4Migration(),
            PreferenceStoreV5Migration(),
        )
    }
)

/**
 * 2026-10-03 security pass - startup hook that rewrites a legacy plaintext store into the
 * wrapped form; idempotent, see [PreferencesEncryptionMigrator].
 */
internal suspend fun migrateSettingsStoreToEncrypted(context: Context) =
    PreferencesEncryptionMigrator.migrateStoreEncryption(context.settingsStore)

/**
 * Returns the settings that are SAFE to base a write on: the pre-load placeholder
 * ([Settings.dummy], `init = true`) must never be persisted - a startup writer racing the
 * initial disk read would otherwise overwrite every setting with factory defaults (the
 * 2026-10-10 settings-reset incident). Waits for the first real emission when needed.
 */
internal suspend fun loadedSettings(flow: kotlinx.coroutines.flow.StateFlow<Settings>): Settings {
    val current = flow.value
    return if (current.init) flow.first { !it.init } else current
}

private const val SETTINGS_READ_QUICK_RETRIES = 3

internal const val DEFAULT_HEADLESS_MAX_RUNS_PER_DAY = 100
private const val SETTINGS_READ_QUICK_RETRY_MS = 150L
private const val SETTINGS_READ_SLOW_RETRY_MS = 30_000L

class SettingsStore(
    private val context: Context,
    scope: AppScope,
    // Test seams: a JVM test passes its own store and a key that needs no AndroidKeyStore.
    private val dataStore: DataStore<Preferences> = context.settingsStore,
    private val rescueKey: SecretKeyProvider = AndroidKeystoreSecretKeyProvider,
) : KoinComponent {
    companion object {
        // 版本号
        val VERSION = intPreferencesKey("data_version")

        // UI设置
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val THEME_ID = stringPreferencesKey("theme_id")
        val CUSTOM_THEMES = stringPreferencesKey("custom_themes")
        val DISPLAY_SETTING = stringPreferencesKey("display_setting")
        val NETWORK_SETTING = stringPreferencesKey("network_setting")
        val DEVELOPER_MODE = booleanPreferencesKey("developer_mode")

        // 模型选择
        val FAVORITE_MODELS = stringPreferencesKey("favorite_models")
        val LOCKED_CHATS = stringPreferencesKey("locked_chats")
        val SELECT_MODEL = stringPreferencesKey("chat_model")
        val FAST_MODEL = stringPreferencesKey("fast_model")
        val FAST_MODEL_REASONING_LEVEL = stringPreferencesKey("fast_model_reasoning_level")
        val TRANSLATE_MODEL = stringPreferencesKey("translate_model")
        val IMAGE_GENERATION_MODEL = stringPreferencesKey("image_generation_model")
        val TITLE_PROMPT = stringPreferencesKey("title_prompt")
        val TRANSLATION_PROMPT = stringPreferencesKey("translation_prompt")
        val TRANSLATE_THINKING_BUDGET = intPreferencesKey("translate_thinking_budget")
        val OCR_MODEL = stringPreferencesKey("ocr_model")
        val OCR_PROMPT = stringPreferencesKey("ocr_prompt")
        val COMPRESS_MODEL = stringPreferencesKey("compress_model")
        val MEMORY_EXTRACTION_ENABLED = booleanPreferencesKey("memory_extraction_enabled")
        /** Set once the owner's extraction choice is stored under the default-on rule (2026-11-19). */
        val MEMORY_EXTRACTION_CHOICE_KEPT = booleanPreferencesKey("memory_extraction_choice_kept")
        val MEMORY_RELEVANCE_CHECK = booleanPreferencesKey("memory_relevance_check")
        val MEMORY_INSIGHTS = booleanPreferencesKey("memory_insights")
        val MEMORY_EXTRACTION_MODEL = stringPreferencesKey("memory_extraction_model_id")
        val MEMORY_EXTRACTION_FROM_TOOLS = booleanPreferencesKey("memory_extraction_from_tools")
        // Memory plan Batch 2 - the daily self-check, learning from what he does, and the two day logs.
        val MEMORY_SURPRISE_LOOP = booleanPreferencesKey("memory_surprise_loop")
        val MEMORY_USAGE_SUMMARY = booleanPreferencesKey("memory_usage_summary")
        val MEMORY_PLACES_VISITED = booleanPreferencesKey("memory_places_visited")
        val MEMORY_SAY_DO = booleanPreferencesKey("memory_say_do")
        // Memory plan Batch 4 - the self-model at the end of every system prompt.
        val MEMORY_SELF_MODEL = booleanPreferencesKey("memory_self_model")
    val EMBEDDING_MODEL = stringPreferencesKey("embedding_model_id")
    val SKILLS_CATALOG_URL = stringPreferencesKey("skills_catalog_url")
        val COMPRESS_PROMPT = stringPreferencesKey("compress_prompt")
        val ENABLE_AUTO_COMPACTION = booleanPreferencesKey("enable_auto_compaction")
        val ENABLE_PLANNING_PASS = booleanPreferencesKey("enable_planning_pass")
        val SMART_ROUTING_ENABLED = booleanPreferencesKey("smart_routing_enabled")
        val ENABLE_REFLECTION_RETRY = booleanPreferencesKey("enable_reflection_retry")
        // These four toggles shipped with UI + consumers but no DataStore mapping:
        // they silently reverted on restart and no backup could ever carry them.
        val ASSIST_INCLUDE_SCREEN_TEXT = booleanPreferencesKey("assist_include_screen_text")
        val ASSIST_INCLUDE_SCREENSHOT = booleanPreferencesKey("assist_include_screenshot")
        val ASSIST_VOICE_REPLY = booleanPreferencesKey("assist_voice_reply")
        val MODEL_METADATA_AUTO_REFRESH = booleanPreferencesKey("model_metadata_auto_refresh")
        // The dismissed showing id must survive remounts (an ack, not a screen-local hide).
        // Forge persistence - the fields existed since the forge round but were never wired
        val FORGE_ENABLED = booleanPreferencesKey("forge_enabled")
        val COMMITMENT_NUDGES_ENABLED = booleanPreferencesKey("commitment_nudges_enabled")
        val STEP_EFFORT_ROUTING = booleanPreferencesKey("step_effort_routing")
        // Its own gate for commitment extraction.
        val COMMITMENT_EXTRACTION_ENABLED = booleanPreferencesKey("commitment_extraction_enabled")
        // The automation pause + quiet hours + failure-notify fields existed
        // since the automation round but had NO mapping: the scheduled-jobs pause reverted
        // on every process restart (the UI wrote into thin air) and quiet hours had no
        // writer at all. Backup round-trips carry them now (settings serialization).
        val AUTOMATIONS_PAUSED_UNTIL_MS = longPreferencesKey("automations_paused_until_ms")
        val HEADLESS_MAX_RUNS_PER_DAY = intPreferencesKey("headless_max_runs_per_day")
        val WORKFLOW_FAILURE_NOTIFY = booleanPreferencesKey("workflow_failure_notify")
        val AUTOMATION_QUIET_START_HOUR = intPreferencesKey("automation_quiet_start_hour")
        val AUTOMATION_QUIET_END_HOUR = intPreferencesKey("automation_quiet_end_hour")
        val FORGE_LAST_RUN_AT_MS = longPreferencesKey("forge_last_run_at_ms")
        val AUTO_COMPACTION_THRESHOLD_MODE = stringPreferencesKey("auto_compaction_threshold_mode")
        val AUTO_COMPACTION_THRESHOLD_PERCENT = intPreferencesKey("auto_compaction_threshold_percent")
        val AUTO_COMPACTION_THRESHOLD_TOKENS_K = intPreferencesKey("auto_compaction_threshold_tokens_k")
        val AUTO_COMPACTION_KEEP_RECENT_TOOL_CALLS = intPreferencesKey("auto_compaction_keep_recent_tool_calls")
        val CONTEXT_COMPACTION_TARGET_TOKENS_K = intPreferencesKey("context_compaction_target_tokens_k")
        val RESPONSE_STREAM_MAX_RETRIES = intPreferencesKey("response_stream_max_retries")

        // 提供商
        val PROVIDERS = stringPreferencesKey("providers")
        // IDs of built-in providers the user explicitly deleted; the re-seed pass
        // skips these so deletions are sticky across app restarts.
        val DELETED_BUILTIN_PROVIDER_IDS = stringPreferencesKey("deleted_builtin_provider_ids")
        // Names of bundled skills the user explicitly deleted; the seed pass skips these
        // (see Settings.deletedBundledSkills). Missing key -> emptySet(), no migration.
        val DELETED_BUNDLED_SKILLS = stringPreferencesKey("deleted_bundled_skills")

        // 助手
        val SELECT_ASSISTANT = stringPreferencesKey("select_assistant")
        val ASSISTANTS = stringPreferencesKey("assistants")
        val ASSISTANT_TAGS = stringPreferencesKey("assistant_tags")

        // 搜索
        val SEARCH_SERVICES = stringPreferencesKey("search_services")
        val SEARCH_COMMON = stringPreferencesKey("search_common")
        val SEARCH_SELECTED = intPreferencesKey("search_selected")
        val SEARCH_STACK_INTRODUCED = booleanPreferencesKey("search_stack_introduced")
        val YAHOO_SEARCH_INTRODUCED = booleanPreferencesKey("yahoo_search_introduced")
        val CLAY_SWITCH_APPLIED = booleanPreferencesKey("clay_switch_applied")
        val LEAN_CONTEXT_APPLIED = booleanPreferencesKey("lean_context_applied")
        val AUTO_COMPACTION_DEFAULT_APPLIED = booleanPreferencesKey("auto_compaction_default_applied")
        val LEGACY_PROVIDER_REMOVED = booleanPreferencesKey("legacy_provider_removed")
        val PROVIDERS_TIDIED = booleanPreferencesKey("providers_tidied")
        val SEARCH_BLOCKED_DOMAINS = stringPreferencesKey("search_blocked_domains")
        val SEARCH_BOOSTED_DOMAINS = stringPreferencesKey("search_boosted_domains")
        val RESEARCH_WATCHES = stringPreferencesKey("research_watches")
        val ENABLE_WEB_FETCH_TOOLS = booleanPreferencesKey("enable_web_fetch_tools")

        // MCP
        val MCP_SERVERS = stringPreferencesKey("mcp_servers")

        // 子代理
        val SUB_AGENTS = stringPreferencesKey("sub_agents")

        // WebDAV
        val WEBDAV_CONFIG = stringPreferencesKey("webdav_config")

        // S3
        val S3_CONFIG = stringPreferencesKey("s3_config")

        // TTS
        val TTS_PROVIDERS = stringPreferencesKey("tts_providers")
        val SELECTED_TTS_PROVIDER = stringPreferencesKey("selected_tts_provider")
        val DEFAULT_TTS_PLAYBACK_SPEED = floatPreferencesKey("default_tts_playback_speed")

        // ASR
        val ASR_PROVIDERS = stringPreferencesKey("asr_providers")
        val SELECTED_ASR_PROVIDER = stringPreferencesKey("selected_asr_provider")

        // Web Server
        val WEB_SERVER_ENABLED = booleanPreferencesKey("web_server_enabled")
        val WEB_SERVER_PORT = intPreferencesKey("web_server_port")
        val WEB_SERVER_JWT_ENABLED = booleanPreferencesKey("web_server_jwt_enabled")
        val WEB_SERVER_ACCESS_PASSWORD = stringPreferencesKey("web_server_access_password")
        val WEB_SERVER_LOCALHOST_ONLY = booleanPreferencesKey("web_server_localhost_only")

        // Scheduled jobs - completion notification delivery
        val CRON_NOTIFY_ON_SUCCESS = booleanPreferencesKey("cron_notify_on_success")

        // AI logging
        val AI_LOG_LEVEL = stringPreferencesKey("ai_log_level")

        // 提示词注入
        val MODE_INJECTIONS = stringPreferencesKey("mode_injections")
        val LOREBOOKS = stringPreferencesKey("lorebooks")
        val QUICK_MESSAGES = stringPreferencesKey("quick_messages")

        // One-shot default-skill seeding marker (Settings.autoEnabledDefaultSkills). Must be
        // persisted, otherwise the seeder re-adds the defaults on every emission and a user
        // disable can never stick.
        val AUTO_ENABLED_DEFAULT_SKILLS = stringSetPreferencesKey("auto_enabled_default_skills")

        // 备份提醒
        val BACKUP_REMINDER_CONFIG = stringPreferencesKey("backup_reminder_config")

        // 自动快照（本地、仅数据库+设置）
        val AUTO_SNAPSHOT_ENABLED = booleanPreferencesKey("auto_snapshot_enabled")
        val AUTO_SNAPSHOT_INTERVAL_DAYS = intPreferencesKey("auto_snapshot_interval_days")
        val AUTO_SNAPSHOT_KEEP = intPreferencesKey("auto_snapshot_keep")
        val AUTO_SNAPSHOT_LAST_RUN_AT = longPreferencesKey("auto_snapshot_last_run_at")
        val AUTO_SNAPSHOT_DEFAULT_APPLIED = booleanPreferencesKey("auto_snapshot_default_applied")

        // Daily safe backup to a folder the owner picked (the passphrase is never stored here)
        val SAFE_BACKUP_ENABLED = booleanPreferencesKey("safe_backup_enabled")
        val SAFE_BACKUP_TREE_URI = stringPreferencesKey("safe_backup_tree_uri")
        val SAFE_BACKUP_KEEP = intPreferencesKey("safe_backup_keep")
        val SAFE_BACKUP_LAST_SUCCESS_AT = longPreferencesKey("safe_backup_last_success_at")
        val SAFE_BACKUP_LAST_ERROR = stringPreferencesKey("safe_backup_last_error")
        val SAFE_BACKUP_LAST_CHATS = intPreferencesKey("safe_backup_last_chats")
        val SAFE_BACKUP_LAST_BYTES = longPreferencesKey("safe_backup_last_bytes")
        val SAFE_BACKUP_LAST_GOOD = stringPreferencesKey("safe_backup_last_good")
        val SAFE_BACKUP_OFF_PHONE_AT = longPreferencesKey("safe_backup_off_phone_at")
        val SAFE_BACKUP_OFF_PHONE_NOTE = stringPreferencesKey("safe_backup_off_phone_note")
        val SAFE_BACKUP_OFF_PHONE_SINCE = longPreferencesKey("safe_backup_off_phone_since")

        // 统计
        val LAUNCH_COUNT = intPreferencesKey("launch_count")

        // 赞助提醒
        val SPONSOR_ALERT_DISMISSED_AT = intPreferencesKey("sponsor_alert_dismissed_at")

        // Uses the same DataStore singleton without starting settings flows or requiring Koin.
        internal suspend fun restoreBeforeInitialization(context: Context, settings: Settings) {
            persistSettings(context.settingsStore, settings)
        }

        private suspend fun persistSettings(dataStore: DataStore<Preferences>, settings: Settings): Preferences =
            dataStore.edit { preferences ->
                preferences[DYNAMIC_COLOR] = settings.dynamicColor
                preferences[THEME_ID] = settings.themeId
                preferences[CUSTOM_THEMES] = JsonInstant.encodeToString(settings.customThemes)
                preferences[DEVELOPER_MODE] = settings.developerMode
                preferences[DISPLAY_SETTING] = JsonInstant.encodeToString(
                    settings.displaySetting.copy(
                        pasteLongTextThreshold = settings.displaySetting.pasteLongTextThreshold.coerceIn(100, 10000)
                    )
                )
                preferences[NETWORK_SETTING] = JsonInstant.encodeToString(settings.networkSetting)

                preferences[FAVORITE_MODELS] = JsonInstant.encodeToString(settings.favoriteModels)
                preferences[LOCKED_CHATS] = JsonInstant.encodeToString(settings.lockedChatIds)
                preferences[SELECT_MODEL] = settings.chatModelId.toString()
                preferences[FAST_MODEL] = settings.fastModelId.toString()
                preferences[FAST_MODEL_REASONING_LEVEL] = settings.fastModelReasoningLevel.name
                preferences[TRANSLATE_MODEL] = settings.translateModeId.toString()
                preferences[IMAGE_GENERATION_MODEL] = settings.imageGenerationModelId.toString()
                preferences[TITLE_PROMPT] = settings.titlePrompt
                preferences[TRANSLATION_PROMPT] = settings.translatePrompt
                preferences[TRANSLATE_THINKING_BUDGET] = settings.translateThinkingBudget
                preferences[OCR_MODEL] = settings.ocrModelId.toString()
                preferences[OCR_PROMPT] = settings.ocrPrompt
                preferences[COMPRESS_MODEL] = settings.compressModelId.toString()
                preferences[MEMORY_EXTRACTION_ENABLED] = settings.memoryExtractionEnabled
                preferences[MEMORY_EXTRACTION_CHOICE_KEPT] = true
                preferences[MEMORY_RELEVANCE_CHECK] = settings.memoryRelevanceCheck
                preferences[MEMORY_INSIGHTS] = settings.memoryInsightsEnabled
                preferences[MEMORY_EXTRACTION_MODEL] = settings.memoryExtractionModelId.toString()
                preferences[MEMORY_EXTRACTION_FROM_TOOLS] = settings.memoryExtractionFromToolsEnabled
                preferences[MEMORY_SURPRISE_LOOP] = settings.memorySurpriseLoop
                preferences[MEMORY_USAGE_SUMMARY] = settings.memoryUsageSummary
                preferences[MEMORY_PLACES_VISITED] = settings.memoryPlacesVisited
                preferences[MEMORY_SAY_DO] = settings.memorySayDo
                preferences[MEMORY_SELF_MODEL] = settings.memorySelfModel
                preferences[EMBEDDING_MODEL] = settings.embeddingModelId.toString()
                preferences[SKILLS_CATALOG_URL] = settings.skillsCatalogUrl
                preferences[COMPRESS_PROMPT] = settings.compressPrompt
                preferences[ENABLE_AUTO_COMPACTION] = settings.enableAutoCompaction
                preferences[ENABLE_PLANNING_PASS] = settings.enablePlanningPass
                preferences[SMART_ROUTING_ENABLED] = settings.smartRoutingEnabled
                preferences[ENABLE_REFLECTION_RETRY] = settings.enableReflectionRetry
                preferences[FORGE_ENABLED] = settings.forgeEnabled
                preferences[COMMITMENT_NUDGES_ENABLED] = settings.commitmentNudgesEnabled
                preferences[STEP_EFFORT_ROUTING] = settings.stepEffortRouting
                preferences[COMMITMENT_EXTRACTION_ENABLED] = settings.commitmentExtractionEnabled
                preferences[FORGE_LAST_RUN_AT_MS] = settings.forgeLastRunAtMs
                preferences[AUTOMATIONS_PAUSED_UNTIL_MS] = settings.automationsPausedUntilMs
                preferences[HEADLESS_MAX_RUNS_PER_DAY] = settings.headlessMaxRunsPerDay
                preferences[WORKFLOW_FAILURE_NOTIFY] = settings.workflowFailureNotify
                val quietStart = settings.automationQuietStartHour
                if (quietStart != null) preferences[AUTOMATION_QUIET_START_HOUR] = quietStart
                else preferences.remove(AUTOMATION_QUIET_START_HOUR)
                val quietEnd = settings.automationQuietEndHour
                if (quietEnd != null) preferences[AUTOMATION_QUIET_END_HOUR] = quietEnd
                else preferences.remove(AUTOMATION_QUIET_END_HOUR)
                preferences[ASSIST_INCLUDE_SCREEN_TEXT] = settings.assistIncludeScreenText
                preferences[ASSIST_INCLUDE_SCREENSHOT] = settings.assistIncludeScreenshot
                preferences[ASSIST_VOICE_REPLY] = settings.assistVoiceReply
                preferences[MODEL_METADATA_AUTO_REFRESH] = settings.modelMetadataAutoRefresh
                preferences[AUTO_COMPACTION_THRESHOLD_MODE] = settings.autoCompactionThresholdMode.name
                preferences[AUTO_COMPACTION_THRESHOLD_PERCENT] =
                    settings.autoCompactionThresholdPercent.coerceIn(5, 95)
                preferences[AUTO_COMPACTION_THRESHOLD_TOKENS_K] =
                    settings.autoCompactionThresholdTokensK.coerceIn(1, Int.MAX_VALUE / 1_000)
                preferences[AUTO_COMPACTION_KEEP_RECENT_TOOL_CALLS] =
                    settings.autoCompactionKeepRecentToolCalls.coerceIn(0, 1_000)
                settings.contextCompactionTargetTokensK?.let { targetTokensK ->
                    preferences[CONTEXT_COMPACTION_TARGET_TOKENS_K] =
                        targetTokensK.coerceIn(1, Int.MAX_VALUE / 1_000)
                } ?: preferences.remove(CONTEXT_COMPACTION_TARGET_TOKENS_K)
                preferences[RESPONSE_STREAM_MAX_RETRIES] = settings.responseStreamMaxRetries.coerceIn(0, 10)

                preferences[PROVIDERS] = JsonInstant.encodeToString(settings.providers)
                preferences[DELETED_BUILTIN_PROVIDER_IDS] = JsonInstant.encodeToString(
                    settings.deletedBuiltInProviderIds.map { it.toString() }.toSet()
                )
                preferences[DELETED_BUNDLED_SKILLS] = JsonInstant.encodeToString(settings.deletedBundledSkills)

                preferences[ASSISTANTS] = JsonInstant.encodeToString(settings.assistants)
                preferences[SELECT_ASSISTANT] = settings.assistantId.toString()
                preferences[ASSISTANT_TAGS] = JsonInstant.encodeToString(settings.assistantTags)

                preferences[SEARCH_SERVICES] = JsonInstant.encodeToString(settings.searchServices)
                preferences[SEARCH_COMMON] = JsonInstant.encodeToString(settings.searchCommonOptions)
                // maxOf(0, size - 1) guards the empty-list case: a persisted "[]" for
                // search_services leaves searchServices empty (the ?: default only fires on a
                // missing key, not on an empty array), and coerceIn(0, -1) throws
                // IllegalArgumentException because min > max, crashing every settings write.
                preferences[SEARCH_SELECTED] =
                    settings.searchServiceSelected.coerceIn(0, maxOf(0, settings.searchServices.size - 1))
                preferences[SEARCH_BLOCKED_DOMAINS] = JsonInstant.encodeToString(settings.searchBlockedDomains)
                preferences[SEARCH_STACK_INTRODUCED] = settings.searchStackIntroduced
                preferences[YAHOO_SEARCH_INTRODUCED] = settings.yahooSearchIntroduced
                preferences[CLAY_SWITCH_APPLIED] = settings.claySwitchApplied
                preferences[LEAN_CONTEXT_APPLIED] = settings.leanContextApplied
                preferences[AUTO_COMPACTION_DEFAULT_APPLIED] = settings.autoCompactionDefaultApplied
                preferences[LEGACY_PROVIDER_REMOVED] = settings.legacyProviderRemoved
                preferences[PROVIDERS_TIDIED] = settings.providersTidied
                preferences[SEARCH_BOOSTED_DOMAINS] = JsonInstant.encodeToString(settings.searchBoostedDomains)
                preferences[RESEARCH_WATCHES] = JsonInstant.encodeToString(settings.researchWatches)
                preferences[ENABLE_WEB_FETCH_TOOLS] = settings.enableWebFetchTools

                preferences[MCP_SERVERS] = JsonInstant.encodeToString(settings.mcpServers)
                preferences[SUB_AGENTS] = JsonInstant.encodeToString(settings.subAgents)
                preferences[WEBDAV_CONFIG] = JsonInstant.encodeToString(settings.webDavConfig)
                preferences[S3_CONFIG] = JsonInstant.encodeToString(settings.s3Config)
                preferences[TTS_PROVIDERS] = JsonInstant.encodeToString(settings.ttsProviders)
                settings.selectedTTSProviderId?.let {
                    preferences[SELECTED_TTS_PROVIDER] = it.toString()
                } ?: preferences.remove(SELECTED_TTS_PROVIDER)
                preferences[DEFAULT_TTS_PLAYBACK_SPEED] = settings.defaultTTSPlaybackSpeed.coerceIn(0.5f, 2.0f)
                preferences[ASR_PROVIDERS] = JsonInstant.encodeToString(settings.asrProviders)
                settings.selectedASRProviderId?.let {
                    preferences[SELECTED_ASR_PROVIDER] = it.toString()
                } ?: preferences.remove(SELECTED_ASR_PROVIDER)
                preferences[MODE_INJECTIONS] = JsonInstant.encodeToString(settings.modeInjections)
                preferences[LOREBOOKS] = JsonInstant.encodeToString(settings.lorebooks)
                preferences[QUICK_MESSAGES] = JsonInstant.encodeToString(settings.quickMessages)
                preferences[AUTO_ENABLED_DEFAULT_SKILLS] = settings.autoEnabledDefaultSkills
                preferences[WEB_SERVER_ENABLED] = settings.webServerEnabled
                preferences[WEB_SERVER_PORT] = settings.webServerPort
                preferences[WEB_SERVER_JWT_ENABLED] = settings.webServerJwtEnabled
                preferences[WEB_SERVER_ACCESS_PASSWORD] = settings.webServerAccessPassword
                preferences[WEB_SERVER_LOCALHOST_ONLY] = settings.webServerLocalhostOnly
                preferences[CRON_NOTIFY_ON_SUCCESS] = settings.cronNotifyOnSuccess
                preferences[AI_LOG_LEVEL] = settings.aiLogLevel.preferenceName
                preferences[BACKUP_REMINDER_CONFIG] = JsonInstant.encodeToString(settings.backupReminderConfig)
                preferences[AUTO_SNAPSHOT_ENABLED] = settings.autoSnapshotEnabled
                preferences[AUTO_SNAPSHOT_INTERVAL_DAYS] = settings.autoSnapshotIntervalDays
                preferences[AUTO_SNAPSHOT_KEEP] = settings.autoSnapshotKeep
                preferences[AUTO_SNAPSHOT_LAST_RUN_AT] = settings.autoSnapshotLastRunAt
                preferences[AUTO_SNAPSHOT_DEFAULT_APPLIED] = settings.autoSnapshotDefaultApplied
                preferences[SAFE_BACKUP_ENABLED] = settings.safeBackupEnabled
                preferences[SAFE_BACKUP_TREE_URI] = settings.safeBackupTreeUri
                preferences[SAFE_BACKUP_KEEP] = settings.safeBackupKeep
                preferences[SAFE_BACKUP_LAST_SUCCESS_AT] = settings.safeBackupLastSuccessAt
                preferences[SAFE_BACKUP_LAST_ERROR] = settings.safeBackupLastError
                preferences[SAFE_BACKUP_LAST_CHATS] = settings.safeBackupLastChats
                preferences[SAFE_BACKUP_LAST_BYTES] = settings.safeBackupLastBytes
                preferences[SAFE_BACKUP_LAST_GOOD] = settings.safeBackupLastGoodName
                preferences[SAFE_BACKUP_OFF_PHONE_AT] = settings.safeBackupOffPhoneAt
                preferences[SAFE_BACKUP_OFF_PHONE_NOTE] = settings.safeBackupOffPhoneNote
                preferences[SAFE_BACKUP_OFF_PHONE_SINCE] = settings.safeBackupOffPhoneSince
                preferences[LAUNCH_COUNT] = settings.launchCount
                preferences[SPONSOR_ALERT_DISMISSED_AT] = settings.sponsorAlertDismissedAt
            }
    }

    /**
     * Served while the store cannot be read. It carries `init = true`, so every write guard
     * ([update], [loadedSettings]) refuses or waits instead of persisting it. One instance, so
     * repeated failed reads don't re-emit a "new" value downstream.
     */
    private val unreadablePlaceholder = Settings.dummy()

    /** Keys whose stored value was already kept this process; one copy per key is enough. */
    private val rescuedKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Keeps the stored value of [key] exactly as it is on disk before the next write saves the
     * list without the entries [decodeListTolerant] skipped. Sealed with the store's device key
     * (the value can hold API keys), in noBackupFilesDir/settings-rescue/.
     */
    private fun keepRawSettingsValue(key: String, raw: String) {
        if (!rescuedKeys.add(key)) return
        unannouncedRescues += key
        runCatching {
            val dir = File(context.noBackupFilesDir, "settings-rescue").apply { mkdirs() }
            File(dir, "$key-${System.currentTimeMillis()}.json.enc").apply {
                writeBytes(PrefsFileCipher.wrap(raw.toByteArray(Charsets.UTF_8), rescueKey))
            }
        }.onSuccess {
            Log.w(TAG, "Kept the stored $key value as settings-rescue/${it.name} before dropping entries")
        }.onFailure {
            Log.e(TAG, "Could not keep the stored $key value; its dropped entries go on the next write", it)
        }
    }

    /** Keys kept aside this process that the owner has not been told about yet. */
    private val unannouncedRescues: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * The settings keys an update could not fully read since the last call (each one is kept in
     * settings-rescue/). The app says so once; the next settings write saves what was readable.
     */
    fun takeRescueNotice(): List<String> =
        unannouncedRescues.toList().sorted().also { unannouncedRescues.removeAll(it.toSet()) }

    private inline fun <reified T> Preferences.decodeSection(key: Preferences.Key<String>, default: T): T =
        this[key]?.let { raw ->
            decodeSectionTolerant(raw, JsonInstant.serializersModule.serializer<T>(), default, key.name, ::keepRawSettingsValue)
        } ?: default

    private inline fun <reified T> Preferences.decodeList(key: Preferences.Key<String>): List<T>? =
        this[key]?.let { raw ->
            decodeListTolerant(raw, JsonInstant.serializersModule.serializer<T>(), key.name, ::keepRawSettingsValue)
        }

    /**
     * A failed read used to emit empty preferences: every setting at its default with
     * `init = false`, which the next write then persisted over the real store. A keystore
     * hiccup ([StoreUnavailableException]) gets a few quick retries; after that, and for any
     * other read error, the placeholder goes out and the read is retried slowly until it works.
     */
    private suspend fun FlowCollector<Settings>.retryUnreadableSettings(cause: Throwable, attempt: Long): Boolean =
        retryUnreadable(cause, attempt) { emit(unreadablePlaceholder) }

    private suspend fun retryUnreadable(cause: Throwable, attempt: Long, servePlaceholder: suspend () -> Unit): Boolean {
        if (cause !is IOException) return false
        if (cause is StoreUnavailableException && attempt < SETTINGS_READ_QUICK_RETRIES) {
            Log.w(TAG, "settings store unreadable, quick retry ${attempt + 1}/$SETTINGS_READ_QUICK_RETRIES", cause)
            delay(SETTINGS_READ_QUICK_RETRY_MS shl attempt.toInt())
            return true
        }
        Log.e(
            TAG,
            "settings store unreadable; serving the placeholder (writes blocked), " +
                "next read in ${SETTINGS_READ_SLOW_RETRY_MS / 1000}s",
            cause,
        )
        servePlaceholder()
        delay(SETTINGS_READ_SLOW_RETRY_MS)
        return true
    }

    private suspend fun decodeSettings(preferences: Preferences): Settings = preferences
        .let { preferences ->
            Settings(
                favoriteModels = preferences.decodeList<Uuid>(FAVORITE_MODELS) ?: emptyList(),
                lockedChatIds = preferences.decodeList<String>(LOCKED_CHATS) ?: emptyList(),
                chatModelId = preferences[SELECT_MODEL]?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                    ?: DEFAULT_AUTO_MODEL_ID,
                fastModelId = preferences[FAST_MODEL]?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                    ?: DEFAULT_AUTO_MODEL_ID,
                fastModelReasoningLevel = preferences[FAST_MODEL_REASONING_LEVEL]
                    ?.let { value -> ReasoningLevel.entries.find { it.name == value } }
                    ?: ReasoningLevel.AUTO,
                translateModeId = preferences[TRANSLATE_MODEL]?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                    ?: DEFAULT_AUTO_MODEL_ID,
                imageGenerationModelId = preferences[IMAGE_GENERATION_MODEL]?.let { runCatching { Uuid.parse(it) }.getOrNull() } ?: Uuid.random(),
                titlePrompt = preferences[TITLE_PROMPT] ?: DEFAULT_TITLE_PROMPT,
                translatePrompt = preferences[TRANSLATION_PROMPT] ?: DEFAULT_TRANSLATION_PROMPT,
                translateThinkingBudget = preferences[TRANSLATE_THINKING_BUDGET] ?: 0,
                ocrModelId = preferences[OCR_MODEL]?.let { runCatching { Uuid.parse(it) }.getOrNull() } ?: Uuid.random(),
                ocrPrompt = preferences[OCR_PROMPT] ?: DEFAULT_OCR_PROMPT,
                compressModelId = preferences[COMPRESS_MODEL]?.let { runCatching { Uuid.parse(it) }.getOrNull() } ?: DEFAULT_AUTO_MODEL_ID,
                memoryExtractionEnabled = memoryExtractionFrom(
                    stored = preferences[MEMORY_EXTRACTION_ENABLED],
                    choiceKept = preferences[MEMORY_EXTRACTION_CHOICE_KEPT] == true,
                ),
                memoryRelevanceCheck = preferences[MEMORY_RELEVANCE_CHECK] ?: true,
                memoryInsightsEnabled = preferences[MEMORY_INSIGHTS] ?: true,
                memoryExtractionModelId = preferences[MEMORY_EXTRACTION_MODEL]?.let { runCatching { Uuid.parse(it) }.getOrNull() } ?: DEFAULT_AUTO_MODEL_ID,
                memoryExtractionFromToolsEnabled = preferences[MEMORY_EXTRACTION_FROM_TOOLS] ?: false,
                memorySurpriseLoop = preferences[MEMORY_SURPRISE_LOOP] ?: true,
                memoryUsageSummary = preferences[MEMORY_USAGE_SUMMARY] ?: false,
                memoryPlacesVisited = preferences[MEMORY_PLACES_VISITED] ?: false,
                memorySayDo = preferences[MEMORY_SAY_DO] ?: true,
                memorySelfModel = preferences[MEMORY_SELF_MODEL] ?: true,
                embeddingModelId = preferences[EMBEDDING_MODEL]?.let { runCatching { Uuid.parse(it) }.getOrNull() } ?: DEFAULT_AUTO_MODEL_ID,
                skillsCatalogUrl = preferences[SKILLS_CATALOG_URL].orEmpty(),
                compressPrompt = preferences[COMPRESS_PROMPT] ?: DEFAULT_COMPRESS_PROMPT,
                assistantId = preferences[SELECT_ASSISTANT]?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                    ?: DEFAULT_ASSISTANT_ID,
                enableAutoCompaction = preferences[ENABLE_AUTO_COMPACTION] ?: true,
                enablePlanningPass = preferences[ENABLE_PLANNING_PASS] != false,
                smartRoutingEnabled = preferences[SMART_ROUTING_ENABLED] == true,
                enableReflectionRetry = preferences[ENABLE_REFLECTION_RETRY] != false,
                forgeEnabled = preferences[FORGE_ENABLED] == true,
                commitmentNudgesEnabled = preferences[COMMITMENT_NUDGES_ENABLED] != false,
                stepEffortRouting = preferences[STEP_EFFORT_ROUTING] != false,
                commitmentExtractionEnabled = preferences[COMMITMENT_EXTRACTION_ENABLED] != false,
                forgeLastRunAtMs = preferences[FORGE_LAST_RUN_AT_MS] ?: 0,
                automationsPausedUntilMs = preferences[AUTOMATIONS_PAUSED_UNTIL_MS] ?: 0L,
                headlessMaxRunsPerDay = preferences[HEADLESS_MAX_RUNS_PER_DAY] ?: DEFAULT_HEADLESS_MAX_RUNS_PER_DAY,
                workflowFailureNotify = preferences[WORKFLOW_FAILURE_NOTIFY] != false,
                automationQuietStartHour = preferences[AUTOMATION_QUIET_START_HOUR],
                automationQuietEndHour = preferences[AUTOMATION_QUIET_END_HOUR],
                assistIncludeScreenText = preferences[ASSIST_INCLUDE_SCREEN_TEXT] != false,
                assistIncludeScreenshot = preferences[ASSIST_INCLUDE_SCREENSHOT] != false,
                assistVoiceReply = preferences[ASSIST_VOICE_REPLY] == true,
                modelMetadataAutoRefresh = preferences[MODEL_METADATA_AUTO_REFRESH] != false,
                autoCompactionThresholdMode = preferences[AUTO_COMPACTION_THRESHOLD_MODE]
                    ?.let { value -> runCatching { AutoCompactionThresholdMode.valueOf(value) }.getOrNull() }
                    ?: AutoCompactionThresholdMode.PERCENT,
                autoCompactionThresholdPercent = (preferences[AUTO_COMPACTION_THRESHOLD_PERCENT] ?: 80)
                    .coerceIn(5, 95),
                autoCompactionThresholdTokensK = (preferences[AUTO_COMPACTION_THRESHOLD_TOKENS_K] ?: 8)
                    .coerceIn(1, Int.MAX_VALUE / 1_000),
                autoCompactionKeepRecentToolCalls =
                    (preferences[AUTO_COMPACTION_KEEP_RECENT_TOOL_CALLS] ?: 5).coerceIn(0, 1_000),
                contextCompactionTargetTokensK = preferences[CONTEXT_COMPACTION_TARGET_TOKENS_K]
                    ?.coerceIn(1, Int.MAX_VALUE / 1_000),
                responseStreamMaxRetries = (preferences[RESPONSE_STREAM_MAX_RETRIES] ?: 5)
                    .coerceIn(0, 10),
                assistantTags = preferences.decodeList<Tag>(ASSISTANT_TAGS) ?: emptyList(),
                providers = preferences.decodeList<ProviderSetting>(PROVIDERS) ?: emptyList(),
                // An unreadable value keeps its rescue copy like the lists around it: read as
                // empty, the next write saved it so, and every deleted built-in provider came back.
                deletedBuiltInProviderIds = preferences.decodeList<Uuid>(DELETED_BUILTIN_PROVIDER_IDS)?.toSet() ?: emptySet(),
                deletedBundledSkills = preferences[DELETED_BUNDLED_SKILLS]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<Set<String>>(raw) }.getOrElse {
                        Log.w(TAG, "Failed to decode deletedBundledSkills, using default", it)
                        emptySet()
                    }
                } ?: emptySet(),
                assistants = preferences.decodeList<Assistant>(ASSISTANTS) ?: emptyList(),
                dynamicColor = preferences[DYNAMIC_COLOR] == true,
                themeId = preferences[THEME_ID] ?: DEFAULT_THEME_ID,
                customThemes = preferences.decodeList<CustomTheme>(CUSTOM_THEMES) ?: emptyList(),
                developerMode = preferences[DEVELOPER_MODE] == true,
                displaySetting = preferences.decodeSection(DISPLAY_SETTING, DisplaySetting()).withCalmChrome(),
                networkSetting = preferences.decodeSection(NETWORK_SETTING, NetworkSetting()),
                // A persisted "[]" used to stay empty (the ?: default only
                // fires on a missing key): search_web then advertised the built-in schema
                // while always failing "no providers are configured".
                searchServices = preferences.decodeList<SearchServiceOptions>(SEARCH_SERVICES)
                    ?.takeIf { it.isNotEmpty() } ?: listOf(SearchServiceOptions.DEFAULT),
                searchCommonOptions = (preferences[SEARCH_COMMON]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<SearchCommonOptions>(raw) }.getOrElse {
                        Log.w(TAG, "Failed to decode searchCommonOptions, using default", it)
                        SearchCommonOptions()
                    }
                } ?: SearchCommonOptions()).let { decoded ->
                    // Heal any previously persisted out-of-range value on read.
                    decoded.copy(
                        resultSize = decoded.resultSize.coerceIn(
                            SearchCommonOptions.RESULT_SIZE_MIN,
                            SearchCommonOptions.RESULT_SIZE_MAX,
                        ),
                    )
                },
                searchServiceSelected = preferences[SEARCH_SELECTED] ?: 0,
                searchStackIntroduced = preferences[SEARCH_STACK_INTRODUCED] == true,
                yahooSearchIntroduced = preferences[YAHOO_SEARCH_INTRODUCED] == true,
                claySwitchApplied = preferences[CLAY_SWITCH_APPLIED] == true,
                leanContextApplied = preferences[LEAN_CONTEXT_APPLIED] == true,
                autoCompactionDefaultApplied = preferences[AUTO_COMPACTION_DEFAULT_APPLIED] == true,
                legacyProviderRemoved = preferences[LEGACY_PROVIDER_REMOVED] == true,
                providersTidied = preferences[PROVIDERS_TIDIED] == true,
                searchBlockedDomains = preferences.decodeList<String>(SEARCH_BLOCKED_DOMAINS) ?: emptyList(),
                searchBoostedDomains = preferences.decodeList<String>(SEARCH_BOOSTED_DOMAINS) ?: emptyList(),
                researchWatches = preferences.decodeList<String>(RESEARCH_WATCHES) ?: emptyList(),
                enableWebFetchTools = preferences[ENABLE_WEB_FETCH_TOOLS] != false,
                mcpServers = preferences.decodeList<McpServerConfig>(MCP_SERVERS) ?: emptyList(),
                // #36: key absent -> emptyList(), exactly like mcpServers above - the
                // whole migration for an existing install that predates this field.
                subAgents = preferences.decodeList<SubAgentProfile>(SUB_AGENTS) ?: emptyList(),
                webDavConfig = preferences.decodeSection(WEBDAV_CONFIG, WebDavConfig()),
                s3Config = preferences.decodeSection(S3_CONFIG, S3Config()),
                ttsProviders = preferences.decodeList<TTSProviderSetting>(TTS_PROVIDERS) ?: emptyList(),
                selectedTTSProviderId = preferences[SELECTED_TTS_PROVIDER]?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                    ?: DEFAULT_SYSTEM_TTS_ID,
                defaultTTSPlaybackSpeed = preferences[DEFAULT_TTS_PLAYBACK_SPEED]?.coerceIn(0.5f, 2.0f) ?: 1.0f,
                asrProviders = preferences.decodeList<ASRProviderSetting>(ASR_PROVIDERS) ?: emptyList(),
                selectedASRProviderId = preferences[SELECTED_ASR_PROVIDER]?.let { runCatching { Uuid.parse(it) }.getOrNull() },
                modeInjections = preferences.decodeList<PromptInjection.ModeInjection>(MODE_INJECTIONS) ?: emptyList(),
                lorebooks = preferences.decodeList<Lorebook>(LOREBOOKS) ?: emptyList(),
                quickMessages = preferences.decodeList<QuickMessage>(QUICK_MESSAGES) ?: emptyList(),
                autoEnabledDefaultSkills = preferences[AUTO_ENABLED_DEFAULT_SKILLS] ?: emptySet(),
                webServerEnabled = preferences[WEB_SERVER_ENABLED] == true,
                webServerPort = preferences[WEB_SERVER_PORT] ?: 8080,
                webServerJwtEnabled = preferences[WEB_SERVER_JWT_ENABLED] == true,
                webServerAccessPassword = preferences[WEB_SERVER_ACCESS_PASSWORD] ?: "",
                webServerLocalhostOnly = resolveWebServerLocalhostOnly(preferences[WEB_SERVER_LOCALHOST_ONLY]),
                // Missing key defaults ON: completion notifications are the delivery path
                // for scheduled results (companion check-ins especially).
                cronNotifyOnSuccess = preferences[CRON_NOTIFY_ON_SUCCESS] != false,
                aiLogLevel = AiLogLevel.fromPreference(preferences[AI_LOG_LEVEL]),
                backupReminderConfig = preferences.decodeSection(BACKUP_REMINDER_CONFIG, BackupReminderConfig()),
                launchCount = preferences[LAUNCH_COUNT] ?: 0,
                autoSnapshotEnabled = preferences[AUTO_SNAPSHOT_ENABLED] == true,
                autoSnapshotIntervalDays = preferences[AUTO_SNAPSHOT_INTERVAL_DAYS] ?: 7,
                autoSnapshotKeep = preferences[AUTO_SNAPSHOT_KEEP] ?: 3,
                autoSnapshotLastRunAt = preferences[AUTO_SNAPSHOT_LAST_RUN_AT] ?: 0L,
                autoSnapshotDefaultApplied = preferences[AUTO_SNAPSHOT_DEFAULT_APPLIED] == true,
                safeBackupEnabled = preferences[SAFE_BACKUP_ENABLED] == true,
                safeBackupTreeUri = preferences[SAFE_BACKUP_TREE_URI].orEmpty(),
                safeBackupKeep = preferences[SAFE_BACKUP_KEEP] ?: 3,
                safeBackupLastSuccessAt = preferences[SAFE_BACKUP_LAST_SUCCESS_AT] ?: 0L,
                safeBackupLastError = preferences[SAFE_BACKUP_LAST_ERROR].orEmpty(),
                safeBackupLastChats = preferences[SAFE_BACKUP_LAST_CHATS] ?: 0,
                safeBackupLastBytes = preferences[SAFE_BACKUP_LAST_BYTES] ?: 0L,
                safeBackupLastGoodName = preferences[SAFE_BACKUP_LAST_GOOD] ?: "",
                safeBackupOffPhoneAt = preferences[SAFE_BACKUP_OFF_PHONE_AT] ?: 0L,
                safeBackupOffPhoneNote = preferences[SAFE_BACKUP_OFF_PHONE_NOTE].orEmpty(),
                safeBackupOffPhoneSince = preferences[SAFE_BACKUP_OFF_PHONE_SINCE] ?: 0L,
                sponsorAlertDismissedAt = preferences[SPONSOR_ALERT_DISMISSED_AT] ?: 0,
            )
        }
        .let {
            val deletedDefaultIds = it.deletedBuiltInProviderIds
            var providers = it.providers.ifEmpty {
                DEFAULT_PROVIDERS.filter { p -> p.id !in deletedDefaultIds }
            }.toMutableList()
            // For existing installs that pre-date the on-device AICore provider being
            // promoted to first-place, hoist it to the top so the user does not have to
            // scroll past every legacy aggregator to find it.
            val aicoreIndex = providers.indexOfFirst { it is ProviderSetting.AICore }
            if (aicoreIndex > 0) {
                val aicoreRow = providers.removeAt(aicoreIndex)
                providers.add(0, aicoreRow)
            }
            DEFAULT_PROVIDERS.forEach { defaultProvider ->
                if (defaultProvider.id in deletedDefaultIds) return@forEach
                if (providers.none { it.id == defaultProvider.id }) {
                    // On-device built-in providers (AICore, LiteRT) are pinned to the top of
                    // the list in the order they appear in DEFAULT_PROVIDERS. Remote provider
                    // defaults continue to append at the end so existing users see no
                    // reordering of their configured remote providers.
                    when (defaultProvider) {
                        is ProviderSetting.AICore -> providers.add(0, defaultProvider.copyProvider())
                        is ProviderSetting.LiteRtLocal -> {
                            // Insert right after AICore, or at 0 if AICore is absent.
                            // indexOfFirst returns -1 when absent; -1 + 1 = 0, so insert at 0.
                            val insertAt = providers.indexOfFirst { it is ProviderSetting.AICore } + 1
                            providers.add(insertAt, defaultProvider.copyProvider())
                        }
                        is ProviderSetting.LlamaCppLocal -> {
                            // Insert right after LiteRtLocal, so it groups with the other
                            // on-device provider instead of appending after every remote
                            // provider below. Falls back to right after AICore, or 0, if
                            // LiteRtLocal is absent - same absent-index fallback as above.
                            val insertAt = providers.indexOfFirst { it is ProviderSetting.LiteRtLocal }
                                .let { if (it >= 0) it + 1 else providers.indexOfFirst { p -> p is ProviderSetting.AICore } + 1 }
                            providers.add(insertAt, defaultProvider.copyProvider())
                        }
                        else -> providers.add(defaultProvider.copyProvider())
                    }
                }
            }
            providers = providers.map { provider ->
                val defaultProvider = DEFAULT_PROVIDERS.find { it.id == provider.id }
                if (defaultProvider != null) {
                    provider.copyProvider(
                        builtIn = defaultProvider.builtIn,
                        description = defaultProvider.description,
                        shortDescription = defaultProvider.shortDescription,
                    )
                } else if (provider.builtIn) {
                    // Built in means one of the seeded defaults, by id. builtIn is not stored, so a
                    // kind that defaults to it (Codex, Grok...) imported under its own id came back
                    // built in on every launch: a name he could not edit, a delete that hid a default.
                    provider.copyProvider(builtIn = false)
                } else provider
            }.toMutableList()
            var assistants = seedAssistants(it.assistants).toMutableList()
            // One-shot upgrade for existing installs that pre-date the agent-core auto-load:
            // if a default-IDed assistant has an empty enabledSkills, treat it as fresh and
            // pin agent-core. Users who deliberately added other skills are untouched.
            assistants = assistants.map { assistant ->
                val isDefault = DEFAULT_ASSISTANTS.any { it.id == assistant.id }
                if (isDefault && assistant.enabledSkills.isEmpty()) {
                    assistant.copy(enabledSkills = setOf("agent-core"))
                } else assistant
            }.toMutableList()
            // One-shot additive enable for newly-bundled default-on skills. Each name is added
            // to every default assistant exactly once, tracked in autoEnabledDefaultSkills, so a
            // user who later disables one is not re-opted-in on the next launch. A brand-new
            // skill cannot have been deliberately disabled before it shipped, so the first add is
            // always safe.
            val skillsToSeed = DEFAULT_AUTO_ENABLED_SKILLS - it.autoEnabledDefaultSkills
            if (skillsToSeed.isNotEmpty()) {
                assistants = assistants.map { assistant ->
                    if (DEFAULT_ASSISTANTS.any { d -> d.id == assistant.id }) {
                        assistant.copy(enabledSkills = assistant.enabledSkills + skillsToSeed)
                    } else assistant
                }.toMutableList()
            }
            val newAutoEnabled = it.autoEnabledDefaultSkills + DEFAULT_AUTO_ENABLED_SKILLS
            val ttsProviders = it.ttsProviders.ifEmpty { DEFAULT_TTS_PROVIDERS }.toMutableList()
            DEFAULT_TTS_PROVIDERS.forEach { defaultTTSProvider ->
                if (ttsProviders.none { provider -> provider.id == defaultTTSProvider.id }) {
                    ttsProviders.add(defaultTTSProvider.copyProvider())
                }
            }
            it.copy(
                providers = providers,
                assistants = assistants,
                autoEnabledDefaultSkills = newAutoEnabled,
                ttsProviders = ttsProviders,
            )
        }
        .let { settings ->
            // 去重并清理无效引用
            val validMcpServerIds = settings.mcpServers.map { it.id }.toSet()
            val validModeInjectionIds = settings.modeInjections.map { it.id }.toSet()
            val validLorebookIds = settings.lorebooks.map { it.id }.toSet()
            val validQuickMessageIds = settings.quickMessages.map { it.id }.toSet()
            val asrProviders = settings.asrProviders.distinctBy { it.id }
            settings.copy(
                providers = settings.providers.distinctBy { it.id }.map { provider ->
                    when (provider) {
                        is ProviderSetting.OpenAI -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        ).withNormalizedEndpoints()

                        is ProviderSetting.Google -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        ).withNormalizedEndpoints()

                        is ProviderSetting.Claude -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        ).withNormalizedEndpoints()

                        is ProviderSetting.AICore -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.LiteRtLocal -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.LlamaCppLocal -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.Codex -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.Grok -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.GeminiOAuth -> provider.copy(
                            models = dropDeniedGeminiOAuthModels(provider.models)
                        )
                    }
                },
                assistants = settings.assistants.distinctBy { it.id }.map { assistant ->
                    assistant.copy(
                        // 过滤掉不存在的 MCP 服务器 ID
                        mcpServers = assistant.mcpServers.filter { serverId ->
                            serverId in validMcpServerIds
                        }.toSet(),
                        // 过滤掉不存在的模式注入 ID
                        modeInjectionIds = assistant.modeInjectionIds.filter { id ->
                            id in validModeInjectionIds
                        }.toSet(),
                        // 过滤掉不存在的 Lorebook ID
                        lorebookIds = assistant.lorebookIds.filter { id ->
                            id in validLorebookIds
                        }.toSet(),
                        // 过滤掉不存在的快捷消息 ID
                        quickMessageIds = assistant.quickMessageIds.filter { id ->
                            id in validQuickMessageIds
                        }.toSet()
                    )
                },
                ttsProviders = settings.ttsProviders.distinctBy { it.id }.map { it.withRetiredModelReplaced() },
                asrProviders = asrProviders,
                selectedASRProviderId = settings.selectedASRProviderId
                    ?.takeIf { id -> asrProviders.any { provider -> provider.id == id } }
                    ?: asrProviders.firstOrNull()?.id,
                favoriteModels = settings.favoriteModels.filter { uuid ->
                    settings.providers.flatMap { it.models }.any { it.id == uuid }
                },
                modeInjections = settings.modeInjections.distinctBy { it.id },
                lorebooks = settings.lorebooks.distinctBy { it.id },
                quickMessages = settings.quickMessages.distinctBy { it.id },
            )
        }
        // Crew (B7): every sub-agent becomes a seat run by a crew member. Its ids are derived, so a
        // decode before the next write and a restored backup land on the same members.
        .let { decoded ->
            CrewIdentityMigration.apply(decoded).also { crewed ->
                if (crewed !== decoded) {
                    Log.i(TAG, "crew: ${crewed.assistants.size - decoded.assistants.size} member(s) made, ${decoded.subAgents.size} library entr(ies) seated")
                }
            }
        }
        // Invalidate the prompt-template cache only when the template-relevant
        // slice of settings ACTUALLY changed. Every write used to nuke it - including
        // launchCount, watermarks and dream stats - so the next LLM call re-parsed every
        // template. The slice covers each assistant's name + message template (the loader's
        // real inputs); a rename or template edit still invalidates immediately.
        .also { settings ->
            val templateSlice = settings.assistants.map { it.id.toString() to (it.name to it.messageTemplate) }
            if (templateSlice != lastTemplateSlice) {
                lastTemplateSlice = templateSlice
                get<PebbleEngine>().templateCache.invalidateAll()
            }
        }

    @Volatile
    private var decodeMemo: Pair<Preferences, Settings>? = null
    private val decodeMutex = kotlinx.coroutines.sync.Mutex()

    /** How many full decodes ran (test seam: one per new Preferences, not one per reader). */
    internal val decodeCount = java.util.concurrent.atomic.AtomicInteger()

    /**
     * The decoded settings for [preferences], decoded once per Preferences instance. DataStore
     * hands every reader the same instance until the next write, so the 70-odd `.first()`
     * readers and the always-on collectors share one decode instead of each running it (on
     * the main thread, before this). It also makes the generated ids for missing keys stable.
     */
    private suspend fun decodeCached(preferences: Preferences): Settings {
        decodeMemo?.let { (p, decoded) -> if (p === preferences) return decoded }
        return decodeMutex.withLock {
            decodeMemo?.let { (p, decoded) -> if (p === preferences || p == preferences) return@withLock decoded }
            decodeCount.incrementAndGet()
            decodeSettings(preferences).also { decodeMemo = preferences to it }
        }
    }

    /**
     * Cold: every `.first()` reads the store again, so a read right after [update] sees the
     * write. The decode runs off the main thread ([decodeCached] makes repeats cheap).
     */
    val settingsFlowRaw = dataStore.data
        .map { decodeCached(it) }
        .retryWhen { cause, attempt -> retryUnreadableSettings(cause, attempt) }
        .flowOn(kotlinx.coroutines.Dispatchers.Default)

    /** Last template-relevant settings projection (see decodeSettings). */
    private var lastTemplateSlice: List<Pair<String, Pair<String, String>>>? = null

    /** The Preferences the last in-process write produced ([updateInternal]). */
    @Volatile
    private var lastWritten: Preferences? = null

    /** Decoded settings with the stored Preferences they came from (null for the placeholder). */
    private val sourcedSettings = dataStore.data
        .map<Preferences, Pair<Preferences?, Settings>> { it to decodeCached(it) }
        .retryWhen { cause, attempt -> retryUnreadable(cause, attempt) { emit(null to unreadablePlaceholder) } }
        .flowOn(kotlinx.coroutines.Dispatchers.Default)

    /**
     * The settings the UI and most readers hold. Decoding runs off the main thread, so a value
     * decoded from an older store state can arrive after a newer write already set this flow
     * ([updateInternal]); applied, it would revert the write in memory and the next update{}
     * would persist the old value. A value whose source is not the last in-process write is
     * therefore stale and skipped (every in-process write goes through [updateInternal]).
     */
    val settingsFlow: MutableStateFlow<Settings> = MutableStateFlow(Settings.dummy()).also { state ->
        scope.launch {
            runCatching {
                sourcedSettings.collect { (source, decoded) ->
                    val written = lastWritten
                    if (source != null && written != null && source !== written && source != written) return@collect
                    state.value = decoded
                }
            }.onFailure { Log.e(TAG, "settings collector stopped", it) }
        }
    }

    suspend fun update(settings: Settings) {
        if(settings.init) {
            Log.w(TAG, "Cannot update dummy settings")
            return
        }
        transformLock.withLock {
            updateInternal(settings)
        }
    }

    /**
     * Unlocked write path: every caller must already hold [transformLock]. Writes disk
     * before memory: if `dataStore.edit` throws (IOException, disk full, a serialization
     * bug), `settingsFlow` must still match what's actually on disk rather than a value
     * that was never persisted, or observers would react to a change that silently rolls
     * back on the next app launch.
     */
    private suspend fun updateInternal(settings: Settings) {
        val unique = settings.withUniqueProviderIds(stored = settingsFlow.value)
        lastWritten = persistSettings(dataStore, unique)
        settingsFlow.value = unique
    }

    /** Serialises every settings write: both transform-based `update {fn}` calls and
     *  direct `update(Settings)` calls (e.g. a WebDAV/S3 restore replacing the whole
     *  settings object), so concurrent callers don't race each other. Without this lock,
     *  two writes dispatched in quick succession could both read `settingsFlow.value`
     *  before either has persisted, then each write its own delta off the same stale
     *  base: last writer wins, the earlier change is silently dropped. The most-visible
     *  repro: rapid-fire taps on per-assistant tool toggles where every other tap
     *  appeared to revert; a restore racing an in-flight transform update is the same
     *  class of bug with worse stakes. */
    private val transformLock = kotlinx.coroutines.sync.Mutex()

    suspend fun update(fn: (Settings) -> Settings) {
        transformLock.withLock {
            // Never derive a write from the pre-load placeholder (see [loadedSettings]):
            // startup writers can race the initial disk read, and persisting the dummy
            // would reset every setting to factory defaults (2026-10-10 incident).
            updateInternal(fn(loadedSettings(settingsFlow)))
        }
    }

    suspend fun updateAssistant(assistantId: Uuid) {
        // Route through the transform lock instead of a bare single-key
        // DataStore write: the direct write left the in-memory Settings stale until the collector
        // republished, so a concurrent update{} could persist the previous assistantId
        // back over the switch (last-writer-wins).
        update { settings -> settings.copy(assistantId = assistantId) }
    }

    suspend fun updateAssistantModel(assistantId: Uuid, modelId: Uuid) {
        // A lead's crew members that ran on its model (a seat with none of its own) follow it.
        update { settings -> settings.withAssistantModel(assistantId, modelId) }
    }

    suspend fun updateAssistantReasoningLevel(assistantId: Uuid, reasoningLevel: ReasoningLevel) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(reasoningLevel = reasoningLevel)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantWebSearch(assistantId: Uuid, enabled: Boolean) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(enableWebSearch = enabled)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantMcpServers(assistantId: Uuid, mcpServers: Set<Uuid>) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(mcpServers = mcpServers)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantInjections(
        assistantId: Uuid,
        modeInjectionIds: Set<Uuid>,
        lorebookIds: Set<Uuid>,
        quickMessageIds: Set<Uuid> = emptySet(),
    ) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(
                            modeInjectionIds = modeInjectionIds,
                            lorebookIds = lorebookIds,
                            quickMessageIds = quickMessageIds,
                        )
                    } else {
                        assistant
                    }
                }
            )
        }
    }
}

/** The theme a fresh install starts on: the first preset (Clay), kept here so the data layer needs no UI import (E12). */
const val DEFAULT_THEME_ID = "clay"

@Serializable
data class Settings(
    @Transient
    val init: Boolean = false,
    val dynamicColor: Boolean = false,
    val themeId: String = DEFAULT_THEME_ID,
    val customThemes: List<CustomTheme> = emptyList(),
    val developerMode: Boolean = false,
    val displaySetting: DisplaySetting = DisplaySetting(),
    val networkSetting: NetworkSetting = NetworkSetting(),
    val favoriteModels: List<Uuid> = emptyList(),
    /** Chats behind a fingerprint or PIN (see LockedChats). */
    val lockedChatIds: List<String> = emptyList(),
    val chatModelId: Uuid = Uuid.random(),
    val fastModelId: Uuid = Uuid.random(),
    val fastModelReasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val imageGenerationModelId: Uuid = Uuid.random(),
    val titlePrompt: String = DEFAULT_TITLE_PROMPT,
    val translateModeId: Uuid = Uuid.random(),
    val translatePrompt: String = DEFAULT_TRANSLATION_PROMPT,
    val translateThinkingBudget: Int = 0,
    /**
     * SOTA round C - plan->act->reflect: a fast-model planning pass drafts a short
     * execution plan for task-shaped turns on non-reasoning models (never headless).
     */
    val enablePlanningPass: Boolean = true,
    /** SOTA plan 6.2 - opt-in: short conversational turns may use the fast model. */
    val smartRoutingEnabled: Boolean = false,
    /**
     * SOTA round C - plan->act->reflect: after a turn force-ends on step exhaustion or a
     * repeated-call loop, one fast-model reflection retries with a different approach.
     */
    val enableReflectionRetry: Boolean = true,
    val ocrModelId: Uuid = Uuid.random(),
    val ocrPrompt: String = DEFAULT_OCR_PROMPT,
    val compressModelId: Uuid = Uuid.random(),

    /**
     * Phase 9.4 - post-turn memory extraction. Global toggle, default ON since 2026-11-19 (the
     * owner's call: memory stayed thin when only the model's own memory_tool wrote it). Costs
     * one small model call per reply; an owner who turns it off keeps it off.
     * The model id follows the compressModelId pattern - DEFAULT_AUTO_MODEL_ID resolved
     * against the configured providers, never a hardcoded model name.
     */
    val memoryExtractionEnabled: Boolean = true,
    /**
     * D5 (2026-11-19, the owner's call): when recall offers several memories for a message, one
     * fast-model call keeps only those that would help answer it. One small call per message.
     */
    val memoryRelevanceCheck: Boolean = true,
    /**
     * D4 (2026-11-19, the owner's call): the nightly pass sums up what 3+ memories say about one
     * person, place or project in a memory of its own. Sources are never changed.
     */
    val memoryInsightsEnabled: Boolean = true,
    val memoryExtractionModelId: Uuid = DEFAULT_AUTO_MODEL_ID,
    /**
     * Memory SOTA program - include user-data tool results (calendar, contacts, calls,
     * messages) in post-turn extraction. Default OFF: those results are sensitive and are
     * only distilled into durable facts when the user opts in.
     */
    val memoryExtractionFromToolsEnabled: Boolean = false,
    /**
     * Memory plan Batch 2 - the daily self-check: hidden forecasts made at night and scored once
     * the day is over. He sees scores and what was wrong, never a forecast beforehand.
     */
    val memorySurpriseLoop: Boolean = true,
    /** Memory plan Batch 2 - a nightly per-app usage summary (needs Usage access). Off until he turns it on. */
    val memoryUsageSummary: Boolean = false,
    /**
     * Memory plan Batch 2 - places visited: stays only, never a GPS trail (needs "Allow all the
     * time" location). Off until he turns it on.
     */
    val memoryPlacesVisited: Boolean = false,
    /** Memory plan Batch 2 - learn from what he does (regenerations, edits, follow-through). */
    val memorySayDo: Boolean = true,
    /**
     * Memory plan Batch 4 - the self-model (his habits, Axon's known mistakes with him, where its
     * picture is weak) rebuilt each night and carried at the end of every system prompt.
     */
    val memorySelfModel: Boolean = true,
    /**
     * Wire-up round - embedding model for semantic memory recall. On DEFAULT_AUTO_MODEL_ID
     * it resolves to the first EMBEDDING-type model of an enabled provider (see
     * resolveEmbeddingModel); a null resolution disables the semantic path entirely and
     * recall falls back to recency. Never a hardcoded model name.
     */
    val embeddingModelId: Uuid = DEFAULT_AUTO_MODEL_ID,
    /**
     * Forge round - the skill foundry. Opt-in: a nightly pass costs a couple of LLM calls
     * (one draft, one sandbox test). The manual "Run now" action runs regardless of this
     * toggle because it is explicit user intent.
     */
    val forgeEnabled: Boolean = false,
    val commitmentNudgesEnabled: Boolean = true,
    /**
     * Full thinking on the step after the owner speaks, light thinking on the steps that only
     * read tool results (OpenAI-compatible hosts, where the effort is a per-request setting).
     */
    val stepEffortRouting: Boolean = true,

    /**
     * Commitment extraction has its own gate. It used to ride the
     * memory master toggle + memory-extraction setting, so disabling memory silently killed
     * the commitment ledger (and the ledger could not be enabled without memory). Default ON:
     * the Commitments page ships as a working feature; nudges were already default-on and had
     * nothing to nudge because extraction never ran.
     */
    val commitmentExtractionEnabled: Boolean = true,
    /** Epoch ms of the last completed Forge pass (proposed / rejected / nothing). */
    val forgeLastRunAtMs: Long = 0,
    /**
     * Wire-up round - remote skills catalog URL. Blank (default) = the bundled assets
     * catalog only; non-blank = try the remote JSON first, fall back to bundled on failure.
     */
    val skillsCatalogUrl: String = "",
    val compressPrompt: String = DEFAULT_COMPRESS_PROMPT,
    val enableAutoCompaction: Boolean = true,
    val autoCompactionThresholdMode: AutoCompactionThresholdMode = AutoCompactionThresholdMode.PERCENT,
    val autoCompactionThresholdPercent: Int = 80,
    val autoCompactionThresholdTokensK: Int = 8,
    /** Number of most-recent executed tool calls kept raw during the first automatic pass. */
    val autoCompactionKeepRecentToolCalls: Int = 5,
    /**
     * Null uses [DEFAULT_CONTEXT_COMPACTION_TARGET_PERCENT] of the active context. A non-null
     * value is an explicit summary target stored in thousands of tokens for easy mobile editing.
     */
    val contextCompactionTargetTokensK: Int? = null,
    /** Additional attempts for Response API streams that fail before yielding content. */
    val responseStreamMaxRetries: Int = 5,
    /**
     * Auto-refresh models.dev metadata on app open when the cache is stale (7 days).
     * Applies to context windows and prices; manual refresh always works regardless.
     */
    val modelMetadataAutoRefresh: Boolean = true,
    val assistantId: Uuid = DEFAULT_ASSISTANT_ID,
    val providers: List<ProviderSetting> = DEFAULT_PROVIDERS,
    /**
     * IDs of built-in providers the user explicitly removed via long-press. The re-seed
     * pass on settings load skips these so deletions stick across app restarts. Without
     * this gate, deleting a default provider would just re-add it on next read.
     */
    val deletedBuiltInProviderIds: Set<Uuid> = emptySet(),
    val assistants: List<Assistant> = DEFAULT_ASSISTANTS,
    /**
     * Names of bundled default-on skills (see [DEFAULT_AUTO_ENABLED_SKILLS]) that have already
     * been seeded into the default assistants' enabledSkills exactly once. Mirrors
     * [deletedBuiltInProviderIds]: it lets a newly-shipped skill auto-enable on upgrade while
     * still respecting a later deliberate user-disable - once a name is recorded here it is
     * never re-added, so toggling it off sticks across launches.
     */
    val autoEnabledDefaultSkills: Set<String> = emptySet(),
    /**
     * Names of bundled skills the user explicitly deleted via [SkillManager.deleteSkill].
     * Recorded outside the skill directory (deletion wipes that directory, sentinel and
     * all), so [SkillManager.seedDefaultSkillsIfNeeded] can tell "never seeded" apart from
     * "seeded, then deleted" and skip re-creating it. A deliberate reinstall through the
     * skill catalog removes the name again.
     */
    val deletedBundledSkills: Set<String> = emptySet(),
    val assistantTags: List<Tag> = emptyList(),
    @Serializable(with = LenientSearchServiceListSerializer::class)
    val searchServices: List<SearchServiceOptions> = listOf(SearchServiceOptions.DEFAULT),
    val searchCommonOptions: SearchCommonOptions = SearchCommonOptions(),
    val searchServiceSelected: Int = 0,
    /** Free-search follow-up: one-time marker - Bing/Wikipedia appended + DDG region pinned. */
    val searchStackIntroduced: Boolean = false,
    /** Research upgrade R2.2: one-time marker - Yahoo appended for installs that ran the stack above. */
    val yahooSearchIntroduced: Boolean = false,
    /** Paper & Clay rollout: one-time marker - this install was moved to the Clay theme once. */
    val claySwitchApplied: Boolean = false,
    /** One-time marker - deferred tool loading was switched on for the existing assistants. */
    val leanContextApplied: Boolean = false,
    /** One-time marker - automatic shrinking of long chats was switched on for this install. */
    val autoCompactionDefaultApplied: Boolean = false,
    /** One-time marker - the retired built-in upstream provider was removed from the list. */
    val legacyProviderRemoved: Boolean = false,
    val providersTidied: Boolean = false,
    /** Ops round - user domain rules for search results (block list wins, boost to front). */
    val searchBlockedDomains: List<String> = emptyList(),
    val searchBoostedDomains: List<String> = emptyList(),
    /** Questions researched again every week (living reports). In the settings so a backup carries them. */
    val researchWatches: List<String> = emptyList(),
    val enableWebFetchTools: Boolean = true,
    /**
     * A1 (digital-assistant role) - panel defaults. The assist panel attaches the captured
     * screen text / a downscaled screenshot to each request; Speak replies seeds the
     * panel's per-session toggle. All three are user-visible in
     * Settings -> Digital assistant.
     */
    val assistIncludeScreenText: Boolean = true,
    val assistIncludeScreenshot: Boolean = true,
    val assistVoiceReply: Boolean = false,
    val mcpServers: List<McpServerConfig> = emptyList(),
    /**
     * #36: named sub-agent profiles the model can dispatch to by name via
     * `subagent_dispatch`'s `agent` parameter. MUST default to an empty list so an install
     * that predates this field decodes cleanly - see [SettingsStore.settingsFlowRaw].
     */
    val subAgents: List<SubAgentProfile> = emptyList(),
    val webDavConfig: WebDavConfig = WebDavConfig(),
    val s3Config: S3Config = S3Config(),
    val ttsProviders: List<TTSProviderSetting> = DEFAULT_TTS_PROVIDERS,
    val selectedTTSProviderId: Uuid = DEFAULT_SYSTEM_TTS_ID,
    val defaultTTSPlaybackSpeed: Float = 1.0f,
    val asrProviders: List<ASRProviderSetting> = emptyList(),
    val selectedASRProviderId: Uuid? = null,
    val modeInjections: List<PromptInjection.ModeInjection> = DEFAULT_MODE_INJECTIONS,
    val lorebooks: List<Lorebook> = emptyList(),
    val quickMessages: List<QuickMessage> = emptyList(),
    val webServerEnabled: Boolean = false,
    val webServerPort: Int = 8080,
    val webServerJwtEnabled: Boolean = false,
    val webServerAccessPassword: String = "",
    // Loopback-only by default: reaching the API from other devices on the LAN is an
    // explicit opt-in (the settings toggle flips this, and a restart rebinds the socket).
    val webServerLocalhostOnly: Boolean = true,
    /**
     * Post a completion notification - result preview + inline reply - when a scheduled
     * LLM job finishes. Stored key-value; a missing key defaults this ON.
     */
    val cronNotifyOnSuccess: Boolean = true,
    // Global automation controls: a temporary pause (epoch ms; 0 = off)
    // and a daily quiet window where CRON fires defer to the window's end.
    val automationsPausedUntilMs: Long = 0L,
    // A cap on background runs a day, scheduled jobs and workflows together (0 = no cap).
    // Manual runs are never held back by it.
    val headlessMaxRunsPerDay: Int = DEFAULT_HEADLESS_MAX_RUNS_PER_DAY,
    // A workflow fire that lands FAILED posts a notification (default on).
    val workflowFailureNotify: Boolean = true,
    val automationQuietStartHour: Int? = null,
    val automationQuietEndHour: Int? = null,
    val aiLogLevel: AiLogLevel = AiLogLevel.INFO,
    val backupReminderConfig: BackupReminderConfig = BackupReminderConfig(),
    val launchCount: Int = 0,
    /** Automatic local quick snapshots (database + settings only; no files/credentials). */
    val autoSnapshotEnabled: Boolean = false,
    val autoSnapshotIntervalDays: Int = 7,
    val autoSnapshotKeep: Int = 3,
    val autoSnapshotLastRunAt: Long = 0L,
    /** One-time marker - the weekly copy on this phone was switched on once for this install. */
    val autoSnapshotDefaultApplied: Boolean = false,
    /**
     * Daily safe backup: a full backup with API keys, encrypted with the owner's passphrase and
     * written to a phone folder they picked, so it survives an uninstall. The tree URI is not a
     * secret; the passphrase lives in SafeBackupPassphraseStore, never in Settings.
     */
    val safeBackupEnabled: Boolean = false,
    val safeBackupTreeUri: String = "",
    val safeBackupKeep: Int = 3,
    val safeBackupLastSuccessAt: Long = 0L,
    val safeBackupLastError: String = "",
    /** What the last safe backup held when it was opened back up and checked. */
    val safeBackupLastChats: Int = 0,
    val safeBackupLastBytes: Long = 0L,
    /** The name of the last safe backup that did not shrink sharply; rotation never goes past it while shrunk. */
    val safeBackupLastGoodName: String = "",
    /** When a safe backup last left the phone (WebDAV, S3 or his Telegram chat took it); 0 when none has. */
    val safeBackupOffPhoneAt: Long = 0L,
    /** What the last try to send it off the phone did, shown as-is on the Backup page. */
    val safeBackupOffPhoneNote: String = "",
    /** When sending it off the phone was first tried; Today counts from here while none has left. */
    val safeBackupOffPhoneSince: Long = 0L,
    val sponsorAlertDismissedAt: Int = 0,
) {
    companion object {
        // 构造一个用于初始化的settings, 但它不能用于保存，防止使用初始值存储
        fun dummy() = Settings(init = true)
    }
}

@Serializable
enum class AiLogLevel(val preferenceName: String) {
    @SerialName("off")
    OFF("off"),
    @SerialName("info")
    INFO("info"),
    @SerialName("debug")
    DEBUG("debug");

    companion object {
        fun fromPreference(value: String?): AiLogLevel = entries.firstOrNull { it.preferenceName == value } ?: INFO
    }
}

@Serializable
data class NetworkSetting(
    val userAgent: String = "",
    val proxyUrl: String = "",
    val proxyUsername: String = "",
    val proxyPassword: String = "",
    val enableAutoRetry: Boolean = true,
    /**
     * My servers: the hosts on his own network the built-in web tool may reach, only in runs he is
     * present for (an in-app chat or his Telegram chat). Each entry is a name, `*.suffix`, an IP or
     * a CIDR range ([me.rerere.rikkahub.data.ai.net.MyServers]); a stored list is checked again
     * whenever it is read.
     */
    val myServers: List<String> = emptyList(),
)

@Serializable
enum class ChatFontFamily {
    @SerialName("default")
    DEFAULT,
    @SerialName("serif")
    SERIF,
    @SerialName("monospace")
    MONOSPACE,

    @SerialName("custom")
    CUSTOM,
}

@Serializable
data class DisplaySetting(
    val userAvatar: Avatar = Avatar.Dummy,
    val userNickname: String = "",
    val useAppIconStyleLoadingIndicator: Boolean = true,
    // Calm messages: the faces show, but no model name above each reply; a reply names its model
    // only when the model changes. Existing installs are moved over once (withCalmChrome).
    val showUserAvatar: Boolean = true,
    val showAssistantBubble: Boolean = false,
    val bubbleOpacity: Float = 1.0f,
    val showModelIcon: Boolean = true,
    val showModelName: Boolean = false,
    val showDateTimeInMessage: Boolean = false,
    val showTokenUsage: Boolean = true,
    /**
     * Wire-up round - when on (default), volatile placeholders (battery level, date) are
     * not substituted where they appear; their values travel in the per-turn volatile
     * context block so the stable prompt prefix stays cacheable. Off restores the legacy
     * in-place substitution.
     */
    val cacheFriendlyPlaceholders: Boolean = true,
    val showThinkingContent: Boolean = true,
    val autoCloseThinking: Boolean = true,
    val updateCheckDisabledUntilEpochMillis: Long = 0L,
    // One scroll control: the jump pill. The previous/next jumper is opt-in.
    val showMessageJumper: Boolean = false,
    val messageJumperOnLeft: Boolean = false,
    /** One-time marker - the calm message defaults above were applied to this install once. */
    val calmChromeApplied: Boolean = false,
    /** One-time marker - the faces an earlier calm move turned off were turned back on once. */
    val facesRestored: Boolean = false,
    /** Premium batch 2 - the paper colour follows the time of day (Theme page switch). */
    val livingPaper: Boolean = true,
    val fontSizeRatio: Float = 1.0f,
    val enableMessageGenerationHapticEffect: Boolean = false,
    val skipCropImage: Boolean = true,
    // Privacy: blank the window in screenshots/recents (FLAG_SECURE).
    val secureWindow: Boolean = false,
    // Privacy: notification bodies show a placeholder while locked.
    val hideNotificationContentOnLockScreen: Boolean = true,
    val enableNotificationOnMessageGeneration: Boolean = false,
    val enableLiveUpdateNotification: Boolean = false,
    // The floating reply bubble over other apps while a reply writes ("display over other apps").
    val replyBubble: Boolean = true,
    // The chat offered the bubble's permission once; it does not ask again.
    val replyBubbleAsked: Boolean = false,
    val codeBlockAutoWrap: Boolean = false,
    val codeBlockAutoCollapse: Boolean = false,
    val showLineNumbers: Boolean = false,
    val ttsOnlyReadQuoted: Boolean = false,
    val ttsOnlyReadOutsideBrackets: Boolean = false,
    val autoPlayTTSAfterGeneration: Boolean = false,
    /**
     * SOTA round C - streaming voice: speak completed sentences while the model is still
     * writing (only when auto-play is on). Quote-filtered reads stay non-streaming.
     */
    val streamTtsWhileGenerating: Boolean = true,
    val pasteLongTextAsFile: Boolean = false,
    val pasteLongTextThreshold: Int = 1000,
    /** E6 - a reply that did things gets a second look by the fast model, which sets a wrong claim straight. */
    val checkTaskAnswers: Boolean = true,
    val sendOnEnter: Boolean = false,
    val enableAutoScroll: Boolean = true,
    /** On send, the question moves to the top and the answer writes below it (no chasing the stream). */
    val pinQuestionOnSend: Boolean = true,
    val enableLatexRendering: Boolean = true,
    val enableBlurEffect: Boolean = false,
    val chatFontFamily: ChatFontFamily = ChatFontFamily.DEFAULT,
    val chatCustomFontPath: String = "",
    val chatCustomFontName: String = "",
    val enableVolumeKeyScroll: Boolean = false,
    val volumeKeyScrollRatio: Float = 1.0f,
)

/**
 * Calm messages, once per install: the per-message model name and the floating jumper go off the
 * first time these settings are read. The faces (your avatar, the assistant's picture) come on once
 * as well, since an earlier version of this move turned them off. Each marker travels with the next
 * save, so a switch the owner changes afterwards keeps its new value.
 */
internal fun DisplaySetting.withCalmChrome(): DisplaySetting {
    val calm = if (calmChromeApplied) {
        this
    } else {
        copy(
            showModelName = false,
            showMessageJumper = false,
            calmChromeApplied = true,
        )
    }
    return if (calm.facesRestored) calm else calm.copy(showUserAvatar = true, showModelIcon = true, facesRestored = true)
}

@Serializable
data class WebDavConfig(
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val path: String = "rikkahub_backups",
    val items: List<BackupItem> = listOf(
        BackupItem.DATABASE,
        BackupItem.FILES
    ),
) {
    @Serializable
    enum class BackupItem {
        DATABASE,
        FILES,

        /** Wire-up round - user files from the Linux workspace (`workspaces/<root>/files/`).
         *  The rootfs and temp areas are never archived. Off by default. */
        WORKSPACE,

        /** Provider API keys, bot tokens, and WebDAV/S3 credentials. Off by default;
         *  enabling it additionally writes `secrets.json` into the archive. */
        CREDENTIALS,
    }
}

@Serializable
data class BackupReminderConfig(
    val enabled: Boolean = false,
    val intervalDays: Int = 7,
    val lastBackupTime: Long = 0L,
    // The card's X survives rotation/restart (snoozes for a day).
    val dismissedAt: Long = 0L,
)

/**
 * The ONE "can this provider make a call?" predicate. The settings hub and
 * the Doctor used to answer differently (Doctor counted a keyed-but-DISABLED provider as
 * configured while the hub showed the red banner), so the two screens contradicted.
 */
fun ProviderSetting.isUsable(): Boolean =
    enabled && models.isNotEmpty() && when (this) {
        is ProviderSetting.AICore,
        is ProviderSetting.LiteRtLocal,
        is ProviderSetting.LlamaCppLocal,
        -> true // on-device, keyless
        is ProviderSetting.Codex,
        is ProviderSetting.Grok,
        is ProviderSetting.GeminiOAuth,
        -> true // OAuth: account presence lives in the per-provider repositories
        is ProviderSetting.OpenAI -> apiKey.isNotBlank()
        is ProviderSetting.Claude -> apiKey.isNotBlank()
        is ProviderSetting.Google -> apiKey.isNotBlank()
    }

fun Settings.isNotConfigured(): Boolean = providers.none { provider ->
    // The old predicate (`all { models.isEmpty() }`) could NEVER fire; the
    // gate asks the real question via the shared predicate.
    provider.isUsable()
}

fun Settings.findModelById(uuid: Uuid?, fallback: Uuid? = null): Model? {
    if (uuid == null && fallback == null) return null
    return uuid?.let { this.providers.findModelById(it) }
        ?: fallback?.let { this.providers.findModelById(it) }
}

fun List<ProviderSetting>.findModelById(uuid: Uuid): Model? {
    this.forEach { setting ->
        setting.models.forEach { model ->
            if (model.id == uuid) {
                return model
            }
        }
    }
    return null
}

fun Settings.getCurrentChatModel(): Model? {
    return findModelById(this.getCurrentAssistant().chatModelId ?: this.chatModelId)
}

/**
 * Settings as an open chat sees them: a model picked for this chat ([chatModelId]) stands in for
 * the current assistant's default, so the header, composer and context meter all show what this
 * chat sends with. Display only; [withoutConversationModel] keeps it out of saved settings.
 */
fun Settings.forConversation(chatModelId: Uuid?): Settings {
    if (chatModelId == null || findModelById(chatModelId) == null) return this
    val current = getCurrentAssistant()
    if (current.chatModelId == chatModelId) return this
    return copy(assistants = assistants.map { if (it.id == current.id) it.copy(chatModelId = chatModelId) else it })
}

/**
 * [this] (edited from a chat's [forConversation] view) with the chat's own pick taken back out:
 * an assistant whose model only matches because of [chatModelId] keeps the default [stored] has.
 * Picking a model in one chat used to silently change it for every chat of that assistant.
 */
fun Settings.withoutConversationModel(stored: Settings, chatModelId: Uuid?): Settings {
    if (chatModelId == null) return this
    return copy(assistants = assistants.map { edited ->
        val before = stored.assistants.firstOrNull { it.id == edited.id }
        if (before != null && edited.chatModelId == chatModelId && before.chatModelId != chatModelId) {
            edited.copy(chatModelId = before.chatModelId)
        } else {
            edited
        }
    })
}

/**
 * These settings with [edited] saved as the chat screen changed it. The screen reads an assistant whose
 * model may be the chat's own pick ([forConversation]); the default is set only on the assistant's page,
 * so the stored one always stays.
 */
internal fun Settings.withAssistantEdited(edited: Assistant): Settings =
    copy(assistants = assistants.map { if (it.id == edited.id) edited.copy(chatModelId = it.chatModelId) else it })

/**
 * One provider per id in a settings write. Two providers with one id (an import that kept the
 * sender's id: a built-in provider has the same id on every phone) crashed the provider list on its
 * duplicate key, and the next decode kept the first copy, dropping the owner's key and models. The
 * copy [stored] already holds under that id wins; with none stored, the first.
 */
internal fun Settings.withUniqueProviderIds(stored: Settings): Settings {
    if (providers.distinctBy { it.id }.size == providers.size) return this
    val before = stored.providers.associateBy { it.id }
    val keep = providers.groupBy { it.id }.mapValues { (id, copies) ->
        val old = before[id]
        copies.firstOrNull { it === old } ?: copies.firstOrNull { it == old } ?: copies.first()
    }
    val seen = HashSet<Uuid>()
    return copy(providers = providers.filter { it === keep[it.id] && seen.add(it.id) })
}

private const val FALLBACK_CONTEXT_COMPACTION_TARGET_TOKENS = 2_000

/** Returns the configured summary target, defaulting to 1% of the active context. */
fun Settings.getContextCompactionTargetTokens(contextLength: Int?): Int {
    val configured = contextCompactionTargetTokensK
        ?.toLong()
        ?.coerceAtLeast(1L)
        ?.times(1_000L)
    if (configured != null) {
        return configured.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
    return contextLength
        ?.takeIf { it > 0 }
        ?.let { length ->
            (length.toLong() * DEFAULT_CONTEXT_COMPACTION_TARGET_PERCENT / 100L)
                .coerceAtLeast(1L)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
        }
        ?: FALLBACK_CONTEXT_COMPACTION_TARGET_TOKENS
}

/** Uses the token-threshold setting as the model context ceiling when that mode is active. */
fun Settings.getCompactionContextLength(model: Model?): Int? =
    autoCompactionThresholdTokensK
        .takeIf { autoCompactionThresholdMode == AutoCompactionThresholdMode.TOKENS }
        ?.toLong()
        ?.coerceAtLeast(1L)
        ?.times(1_000L)
        ?.coerceAtMost(Int.MAX_VALUE.toLong())
        ?.toInt()
        ?: model?.let { resolveContextLength(it) }

fun Settings.getCurrentAssistant(): Assistant {
    return this.assistants.find { it.id == assistantId } ?: this.assistants.first()
}

fun Settings.getAssistantById(id: Uuid): Assistant? {
    return this.assistants.find { it.id == id }
}

fun Settings.findAssistantById(id: Uuid): Assistant? {
    return this.assistants.firstOrNull { it.id == id }
}

fun Settings.getQuickMessagesOfAssistant(assistant: Assistant) =
    quickMessages.filter { it.id in assistant.quickMessageIds }

fun Settings.getSelectedTTSProvider(): TTSProviderSetting? {
    return ttsProviders.find { it.id == selectedTTSProviderId } ?: ttsProviders.firstOrNull()
}

fun Settings.getSelectedASRProvider(): ASRProviderSetting? {
    return selectedASRProviderId?.let { id ->
        asrProviders.find { it.id == id }
    } ?: asrProviders.firstOrNull()
}

fun Model.findProvider(providers: List<ProviderSetting>, checkOverwrite: Boolean = true): ProviderSetting? {
    val provider = findModelProviderFromList(providers) ?: return null
    val providerOverwrite = this.providerOverwrite
    if (checkOverwrite && providerOverwrite != null) {
        return providerOverwrite.copyProvider(models = emptyList())
    }
    return provider
}

private fun Model.findModelProviderFromList(providers: List<ProviderSetting>): ProviderSetting? {
    providers.forEach { setting ->
        setting.models.forEach { model ->
            if (model.id == this.id) {
                return setting
            }
        }
    }
    return null
}

internal val DEFAULT_ASSISTANT_ID = Uuid.parse("0950e2dc-9bd5-4801-afa3-aa887aa36b4e")

/**
 * Bundled skills shipped enabled-by-default on top of agent-core. The behavioral
 * `autonomous-agent` skill is lazy since 2026-11-05 (loaded with use_skill for long tasks); `openclaw-converter` is lazy
 * (loaded on demand). Both are seeded to disk by [SkillManager.seedDefaultSkillsIfNeeded] and
 * added to the default assistants' enabledSkills once via [Settings.autoEnabledDefaultSkills].
 */
internal val DEFAULT_AUTO_ENABLED_SKILLS = setOf("autonomous-agent", "openclaw-converter")

internal val DEFAULT_ASSISTANTS = listOf(
    Assistant(
        id = DEFAULT_ASSISTANT_ID,
        name = "",
        systemPrompt = "",
        // The agent-core skill bundle (SOUL/HEARTBEAT/TOOLS) ships with the app and is what
        // teaches every model "you are running on RikkaHub, here are the tools, here is how
        // to avoid loops". Auto-enabling it on default assistants means new users get an
        // agent-aware model out of the box without having to discover the skill toggle.
        enabledSkills = setOf("agent-core") + DEFAULT_AUTO_ENABLED_SKILLS,
    ),
    Assistant(
        id = Uuid.parse("3d47790c-c415-4b90-9388-751128adb0a0"),
        name = "",
        systemPrompt = """
            You are a helpful assistant, called {{char}}, based on model {{model_name}}.

            ## Info
            - Date: {{cur_date}}
            - Locale: {{locale}}
            - Timezone: {{timezone}}
            - Device Info: {{device_info}}
            - System Version: {{system_version}}
            - User Nickname: {{user}}

            ## Hint
            - If the user does not specify a language, reply in the user's primary language.
            - Remember to use Markdown syntax for formatting, and use latex for mathematical expressions.
        """.trimIndent(),
        enabledSkills = setOf("agent-core") + DEFAULT_AUTO_ENABLED_SKILLS,
    ),
)

val DEFAULT_SYSTEM_TTS_ID = Uuid.parse("026a01a2-c3a0-4fd5-8075-80e03bdef200")
private val DEFAULT_TTS_PROVIDERS = listOf(
    TTSProviderSetting.SystemTTS(
        id = DEFAULT_SYSTEM_TTS_ID,
        name = "",
    ),
    TTSProviderSetting.OpenAI(
        id = Uuid.parse("e36b22ef-ca82-40ab-9e70-60cad861911c"),
        name = "AiHubMix",
        baseUrl = "https://aihubmix.com/v1",
        model = "gpt-4o-mini-tts",
        voice = "alloy",
    )
)

/**
 * The assistants stored settings start from: the shipped ones on a fresh install only. A shipped
 * assistant the owner deleted stays deleted (they used to be re-added on every start, so the
 * app hid Delete for them).
 */
internal fun seedAssistants(stored: List<Assistant>): List<Assistant> = stored.ifEmpty { DEFAULT_ASSISTANTS }

val DEFAULT_MODE_INJECTIONS = listOf(
    PromptInjection.ModeInjection(
        id = Uuid.parse("b87eaf16-f5cd-4ac1-9e4f-b11ae3a61d74"),
        content = LEARNING_MODE_PROMPT,
        position = InjectionPosition.AFTER_SYSTEM_PROMPT,
        name = "Learning Mode"
    )
)

/**
 * Automatic memory saving is on by default. Every settings save used to write the old default
 * (off) too, so on an existing install "off" was stored without anyone choosing it: until the
 * choice is stored under this rule, a stored off reads as on. After that, off stays off.
 */
internal fun memoryExtractionFrom(stored: Boolean?, choiceKept: Boolean): Boolean =
    if (choiceKept) stored ?: true else true

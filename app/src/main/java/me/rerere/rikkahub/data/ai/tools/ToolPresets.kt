package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.model.Assistant

/**
 * One-tap tool sets for the assistant's tools page. Each preset is a fixed set of
 * [LocalToolOption]s and they nest: Basic sits inside Phone control, which sits inside
 * Everything. Applying a preset only touches the switches the page shows; options without a
 * switch ([HIDDEN_TOOL_OPTIONS]) and NFC on a phone without the chip are kept as they were.
 */
enum class ToolPreset(
    /** Phone control and Everything are large, so they also switch Tool search on. */
    val turnsOnToolSearch: Boolean,
) {
    Basic(turnsOnToolSearch = false),
    PhoneControl(turnsOnToolSearch = true),
    Everything(turnsOnToolSearch = true);

    /** The switches this preset turns on; every other shown switch goes off. */
    fun options(hasNfc: Boolean): Set<LocalToolOption> = when (this) {
        Basic -> BASIC_OPTIONS
        PhoneControl -> PHONE_CONTROL_OPTIONS
        Everything -> if (hasNfc) EVERYTHING_OPTIONS else EVERYTHING_OPTIONS - LocalToolOption.Nfc
    }
}

/** Options the tools page has no switch for: kept only so old saved assistants still decode. */
val HIDDEN_TOOL_OPTIONS: Set<LocalToolOption> = setOf(LocalToolOption.Study)

// The Built-in and Output sections.
private val BASIC_OPTIONS: Set<LocalToolOption> = setOf(
    LocalToolOption.JavascriptEngine,
    LocalToolOption.TimeInfo,
    LocalToolOption.Weather,
    LocalToolOption.Clipboard,
    LocalToolOption.Tts,
    LocalToolOption.AskUser,
    LocalToolOption.Toast,
    LocalToolOption.Notification,
    LocalToolOption.Share,
)

// Basic plus the phone itself: device info, hardware, personal data, media without paid
// generation, scheduled jobs, files, browser and the screen (taps, Enter, app launcher, intents).
private val PHONE_CONTROL_OPTIONS: Set<LocalToolOption> = BASIC_OPTIONS + setOf(
    LocalToolOption.Battery,
    LocalToolOption.AudioInfo,
    LocalToolOption.TelephonyInfo,
    LocalToolOption.WifiInfo,
    LocalToolOption.Sensors,
    LocalToolOption.StorageInfo,
    LocalToolOption.Torch,
    LocalToolOption.Vibrate,
    LocalToolOption.Brightness,
    LocalToolOption.Volume,
    LocalToolOption.Location,
    LocalToolOption.Calendar,
    LocalToolOption.Contacts,
    LocalToolOption.CallLog,
    LocalToolOption.SmsInbox,
    LocalToolOption.CameraPhoto,
    LocalToolOption.MicRecorder,
    LocalToolOption.SpeechToText,
    LocalToolOption.Fingerprint,
    LocalToolOption.NotificationListener,
    LocalToolOption.MediaPlayer,
    LocalToolOption.MediaScanner,
    LocalToolOption.Download,
    LocalToolOption.CronJobs,
    LocalToolOption.Files,
    LocalToolOption.Browser,
    LocalToolOption.ScreenAutomation,
    LocalToolOption.AppLauncher,
    LocalToolOption.SystemIntents,
)

// Phone control plus paid generation, Termux, Shizuku, SSH, Telegram, MCP, skills, workflows,
// sub-agents, SMS sending, keys and the rest of the privileged section.
private val EVERYTHING_OPTIONS: Set<LocalToolOption> = PHONE_CONTROL_OPTIONS + setOf(
    LocalToolOption.MediaGeneration,
    LocalToolOption.Ssh,
    LocalToolOption.TelegramBot,
    LocalToolOption.McpControl,
    LocalToolOption.ExternalAutomation,
    LocalToolOption.Reliability,
    LocalToolOption.SubAgents,
    LocalToolOption.CostGuards,
    LocalToolOption.Workflows,
    LocalToolOption.SkillImport,
    LocalToolOption.JsSkills,
    LocalToolOption.SmsSend,
    LocalToolOption.Wallpaper,
    LocalToolOption.Keystore,
    LocalToolOption.Nfc,
    LocalToolOption.ExternalStorage,
    LocalToolOption.Archive,
    LocalToolOption.Shizuku,
    LocalToolOption.Termux,
)

/** What the page's switches show: hidden options, and NFC without the chip, never count. */
private fun shownSelection(localTools: Collection<LocalToolOption>, hasNfc: Boolean): Set<LocalToolOption> {
    val shown = localTools.toSet() - HIDDEN_TOOL_OPTIONS
    return if (hasNfc) shown else shown - LocalToolOption.Nfc
}

/** The preset the switches match exactly, or null when he picked his own mix (Custom). */
fun matchToolPreset(localTools: Collection<LocalToolOption>, hasNfc: Boolean): ToolPreset? {
    val shown = shownSelection(localTools, hasNfc)
    return ToolPreset.entries.firstOrNull { it.options(hasNfc) == shown }
}

/**
 * [assistant] with [preset]'s switches. Every other field stays, and so do the options the
 * page cannot show; Tool search is only ever turned on, never off.
 */
fun applyToolPreset(assistant: Assistant, preset: ToolPreset, hasNfc: Boolean): Assistant {
    val kept = assistant.localTools.filter { option ->
        option in HIDDEN_TOOL_OPTIONS || (!hasNfc && option == LocalToolOption.Nfc)
    }
    return assistant.copy(
        localTools = (kept + preset.options(hasNfc)).distinct(),
        toolSearchEnabled = assistant.toolSearchEnabled || preset.turnsOnToolSearch,
    )
}

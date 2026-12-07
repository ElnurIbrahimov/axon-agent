package me.rerere.rikkahub.data.ai.tools

/**
 * Per-tool policy metadata, now CONSULTED instead of staged.
 *
 * The approval gate used to be a name denylist: `requiresApproval = name in ALWAYS_ASK`,
 * so every new tool shipped auto-approved until someone remembered to add it, and the
 * 148-name list was the only line of defense. The insecure default is now inverted:
 *
 *  - [AUTO_APPROVED_POLICY_CLASSES] (READ_ONLY / REMOTE_READ) run without a prompt;
 *  - every other class requires approval;
 *  - an unclassified name fails closed (approval + no unattended run).
 *
 * Interactive UX is preserved by [INTERACTIVE_AUTO_APPROVE] (a short, reviewed list of
 * side-effecting tools that are genuinely part of normal use: the agent workspace
 * sandbox, UI affordances, deep research) and headless behavior is preserved by
 * [UNATTENDED_ALLOWED_KEEPS] (the deliberate ALWAYS_ASK/UNATTENDED difference set).
 * Adding a name to either set is a security decision and must carry a comment.
 *
 * [ToolPolicyMetadataTest] scrapes every `name = "..."` tool construction (plus the
 * [me.rerere.rikkahub.browser.BrowserToolDefaults] constants, whose names are
 * indirection) and asserts this map covers them both ways, so the inversion cannot
 * silently miss - or keep a dead - entry.
 *
 * Classes:
 * - READ_ONLY: pure reads (device/state/file reads, local search). No prompt, headless OK.
 * - REMOTE_READ: reads that leave the device (web search/fetch, weather). No prompt,
 *   subject to the UNATTENDED_FORBIDDEN tier for egress.
 * - WRITE_LOCAL: device/file/settings mutations that stay on the device.
 * - WRITE_REMOTE: sends/uploads to remote parties (messages, SSH, telegram).
 * - SPEND: paid remote generation (image/video/TTS/STT/research).
 * - PRIVILEGED: shell, keystore, input injection, capture, sub-agent dispatch.
 */
internal enum class ToolPolicyClass {
    READ_ONLY,
    REMOTE_READ,
    WRITE_LOCAL,
    WRITE_REMOTE,
    SPEND,
    PRIVILEGED,
}

/** Classes that do not require an interactive approval prompt by themselves. */
internal val AUTO_APPROVED_POLICY_CLASSES: Set<ToolPolicyClass> = setOf(
    ToolPolicyClass.READ_ONLY,
    ToolPolicyClass.REMOTE_READ,
)

/**
 * Tools that do the same kind of thing. Every member of a family must carry the same grant rules
 * (asks in a chat, may get Always, may run unattended); ToolFamilyConsistencyTest checks it, so a
 * tool added to a family but missed in one of the rule lists is caught.
 */
internal val TOOL_FAMILIES: Map<String, Set<String>> = mapOf(
    "file writers" to setOf(
        // create_directory is not here: it overwrites nothing.
        "write_text_file", "write_binary_file", "delete_file", "move_file", "copy_file",
        "batch_copy", "batch_delete", "batch_move", "zip_files", "unzip_file",
    ),
    "browser actions" to setOf(
        "browser_type", "browser_click", "browser_submit", "browser_select", "browser_press_key",
        "browser_click_and_read",
    ),
    "device control" to setOf(
        "tap", "long_press", "swipe", "scroll", "set_text", "click_node", "global_action",
        "keyboard_type", "keyboard_press_key", "keyboard_delete", "keyboard_clear",
    ),
    "personal data reads" to setOf(
        "list_call_log", "list_contacts", "search_contacts", "list_sms_inbox", "search_sms",
        "list_recent_notifications", "list_active_notifications",
        // His mail over IMAP, read-only (batch 6).
        "email_list_unread", "email_search", "email_read",
    ),
    // The web-read tools, as OutwardActions defines them (web_fetch, web_extract, scrape_web).
    "web egress" to OutwardActions.WEB_GETS,
    // Offline document files (batch 7): each only adds a NEW file to Documents/Axon.
    // The makers as their own file lists them (make_document, make_slides, make_spreadsheet).
    "document makers" to me.rerere.rikkahub.data.ai.tools.local.DOCUMENT_MAKER_TOOLS,
    // His clock app's alarms and timers (batch 8): ring his phone, only in a turn he is present for.
    "alarm clock" to setOf("set_alarm", "set_timer"),
)

/**
 * Every read of his personal data: the pinnable "personal data reads" family (email, SMS,
 * notifications, contacts, call log) plus what no pin covers: his screen, a field's text, a
 * decrypted secret, where he is, his calendar. The one list behind ShellRisk.readsPersonalData
 * (a later unvouched link counts as carrying data out) and the not_present refusal
 * (personalReadRefused: only he may ask for any of them).
 */
internal val PERSONAL_READ_TOOLS: Set<String> = TOOL_FAMILIES.getValue("personal data reads") + setOf(
    "keystore_decrypt", "read_window_tree", "find_node", "keyboard_read_field", "take_screenshot", "get_location",
    "calendar_query",
)

/**
 * Reviewed interactive auto-approval exceptions.
 *
 * Every entry has a side-effecting/spend class but is deliberately frictionless in a
 * foreground chat: the agent workspace is a sandbox whose whole point is to be written
 * to, the UI affordances are harmless, and the research tools were a documented
 * product decision (see deep_research's ALWAYS_ASK comment). Membership here does NOT
 * make a tool unattended-safe and does NOT override ALWAYS_ASK / NO_ALWAYS_ALLOW.
 */
internal val INTERACTIVE_AUTO_APPROVE: Set<String> = setOf(
    // Documented deliberate: search-driven, its sources are gated, and
    // unattended runs are refused.
    "deep_research",
    // Benign UI affordances: display an image / show a toast. No data leaves the device.
    "show_image",
    "show_toast",
    // Stopping work must never depend on a prompt.
    "subagent_cancel",
    // The room's own task board (a room-only tool): asking the owner for every note a member
    // adds made a team task stall on prompts. Rooms never run unattended.
    "room_task",
    // The room's claims list (C3): the same room-only, local, never-unattended board.
    "room_claims",
    // Read-aloud affordance, or (save_to_file) the same speech saved as an audio file in the chat;
    // SPEND but cheap, and the file only ever goes into his own chat. Unattended is denied.
    "text_to_speech",
    // The document makers (batch 7): they only ever add a NEW file to Documents/Axon (the name,
    // folder and extension are Kotlin's, never an overwrite), made offline with no network, at most
    // 30 a day. UNATTENDED_FORBIDDEN, so no headless run can use the exemption.
    "make_document",
    "make_slides",
    "make_spreadsheet",
    // His clock app's alarms and timers (batch 8): an alarm he asked for in his own chat, set with
    // no clock screen. Refused in any turn he is not present for (not_present, in the tool), and
    // UNATTENDED_FORBIDDEN, so no headless run can use the exemption.
    "set_alarm",
    "set_timer",
    // The workspace is the agent's sandbox: shell + file writes are the feature. All of
    // these are already UNATTENDED_FORBIDDEN, so no headless run can use the exemption.
    "workspace_background_kill",
    "workspace_create_folder",
    "workspace_edit_file",
    "workspace_run_background",
    "workspace_shell",
    "workspace_write_file",
)

/**
 * Reviewed unattended exceptions.
 *
 * The default-deny unattended rule allows only read classes. These names were already
 * allowed to run without a live approval channel by an explicit, documented decision
 * (the ALWAYS_ASK <-> UNATTENDED difference pin): the daily brief needs the calendar,
 * the media transport is inert, browser_open's headless WebView refuses private targets,
 * the research digest is the scheduled brief's digest sibling, and opening the WiFi
 * settings screen is a user-requested navigation. Do not grow this list without the same
 * threat review a new tool gets.
 */
internal val UNATTENDED_ALLOWED_KEEPS: Set<String> = setOf(
    "calendar_query",
    "open_wifi_settings",
    "pause_media",
    "research_digest",
    "seek_media",
    "show_location_on_map",
    // Benign local UI feedback for a user-authored workflow ("toast me when X"): no data
    // leaves the device. (show_image stays refused headless - it hands content to another app.)
    "show_toast",
    "stop_media",
)

internal val TOOL_POLICY_CLASSES: Map<String, ToolPolicyClass> = mapOf(
    // These three lived in reliability/ and costguards/, which the
    // exhaustiveness scrape did not cover, so they were UNCLASSIFIED and failed closed: every
    // "any updates?" and "how much have I spent?" call raised an approval card.
    "check_app_updates" to ToolPolicyClass.REMOTE_READ,
    "check_token_usage" to ToolPolicyClass.READ_ONLY,
    "update_plan" to ToolPolicyClass.READ_ONLY,
    // Writes a redacted bug-report zip and hands back a share URI: still a device mutation.
    "generate_bug_report" to ToolPolicyClass.WRITE_LOCAL,

        "ask_user" to ToolPolicyClass.READ_ONLY,
        "batch_copy" to ToolPolicyClass.WRITE_LOCAL,
        "batch_delete" to ToolPolicyClass.WRITE_LOCAL,
        "batch_move" to ToolPolicyClass.WRITE_LOCAL,
        "browser_back" to ToolPolicyClass.REMOTE_READ,
        "browser_click" to ToolPolicyClass.PRIVILEGED,
        "browser_click_and_read" to ToolPolicyClass.PRIVILEGED,
        "browser_current_url" to ToolPolicyClass.REMOTE_READ,
        "browser_snapshot" to ToolPolicyClass.REMOTE_READ,
        "browser_done" to ToolPolicyClass.READ_ONLY,
        "browser_eval_js" to ToolPolicyClass.PRIVILEGED,
        "browser_forward" to ToolPolicyClass.REMOTE_READ,
        "browser_get_dom" to ToolPolicyClass.REMOTE_READ,
        "browser_get_links" to ToolPolicyClass.REMOTE_READ,
        "browser_get_text" to ToolPolicyClass.REMOTE_READ,
        "browser_open" to ToolPolicyClass.PRIVILEGED,
        "browser_press_key" to ToolPolicyClass.PRIVILEGED,
        "browser_screenshot" to ToolPolicyClass.REMOTE_READ,
        "browser_scroll" to ToolPolicyClass.PRIVILEGED,
        "browser_select" to ToolPolicyClass.PRIVILEGED,
        "browser_submit" to ToolPolicyClass.PRIVILEGED,
        "browser_type" to ToolPolicyClass.PRIVILEGED,
        "browser_wait_for" to ToolPolicyClass.REMOTE_READ,
        // Direct edits of his calendar (batch 8): ask, never unattended, only when he is present.
        "calendar_add_event" to ToolPolicyClass.WRITE_LOCAL,
        "calendar_delete_event" to ToolPolicyClass.WRITE_LOCAL,
        "calendar_query" to ToolPolicyClass.READ_ONLY,
        "calendar_update_event" to ToolPolicyClass.WRITE_LOCAL,
        "click_node" to ToolPolicyClass.PRIVILEGED,
        // The tool has a write path (LocalTools.kt "write" branch), so classifying it as a pure
        // read would hide that effect from the ratchet.
        "clipboard_tool" to ToolPolicyClass.WRITE_LOCAL,
        "conversation_search" to ToolPolicyClass.READ_ONLY,
        "copy_file" to ToolPolicyClass.WRITE_LOCAL,
        "create_calendar_event" to ToolPolicyClass.WRITE_LOCAL,
        "create_contact" to ToolPolicyClass.WRITE_LOCAL,
        "create_directory" to ToolPolicyClass.WRITE_LOCAL,
        "deep_research" to ToolPolicyClass.SPEND,
        // The snippet-only digest sibling also spends (LLM synthesis).
        "research_digest" to ToolPolicyClass.SPEND,
        // Saved-research lookup is a local DB read.
        "research_history" to ToolPolicyClass.READ_ONLY,
        "delete_file" to ToolPolicyClass.WRITE_LOCAL,
        "delete_job" to ToolPolicyClass.WRITE_LOCAL,
        "delete_ssh_host" to ToolPolicyClass.WRITE_LOCAL,
        "dismiss_notification" to ToolPolicyClass.WRITE_LOCAL,
        "download_file" to ToolPolicyClass.REMOTE_READ,
        "edit_image" to ToolPolicyClass.SPEND,
        // Arbitrary QuickJS code, same class as run_js.
        "eval_javascript" to ToolPolicyClass.PRIVILEGED,
        "external_automation_add_trusted_package" to ToolPolicyClass.WRITE_LOCAL,
        "external_automation_remove_trusted_package" to ToolPolicyClass.WRITE_LOCAL,
        "external_automation_set_enabled" to ToolPolicyClass.WRITE_LOCAL,
        "external_automation_status" to ToolPolicyClass.READ_ONLY,
        "file_info" to ToolPolicyClass.READ_ONLY,
        "find_files" to ToolPolicyClass.READ_ONLY,
        "find_node" to ToolPolicyClass.READ_ONLY,
        "generate_bug_report" to ToolPolicyClass.WRITE_LOCAL,
        "generate_image" to ToolPolicyClass.SPEND,
        "generate_video" to ToolPolicyClass.SPEND,
        "generate_music" to ToolPolicyClass.SPEND,
        "get_audio_info" to ToolPolicyClass.READ_ONLY,
        "get_battery_status" to ToolPolicyClass.READ_ONLY,
        "get_brightness" to ToolPolicyClass.READ_ONLY,
        "get_job_history" to ToolPolicyClass.READ_ONLY,
        "get_location" to ToolPolicyClass.READ_ONLY,
        "get_media_status" to ToolPolicyClass.READ_ONLY,
        "get_storage_info" to ToolPolicyClass.READ_ONLY,
        "get_telephony_info" to ToolPolicyClass.READ_ONLY,
        "get_time_info" to ToolPolicyClass.READ_ONLY,
        "get_volume" to ToolPolicyClass.READ_ONLY,
        "get_weather" to ToolPolicyClass.REMOTE_READ,
        "get_wifi_info" to ToolPolicyClass.READ_ONLY,
        "global_action" to ToolPolicyClass.PRIVILEGED,
        "grant_directory_access" to ToolPolicyClass.PRIVILEGED,
        "keyboard_clear" to ToolPolicyClass.PRIVILEGED,
        "keyboard_delete" to ToolPolicyClass.PRIVILEGED,
        "keyboard_editor_info" to ToolPolicyClass.READ_ONLY,
        "keyboard_press_key" to ToolPolicyClass.PRIVILEGED,
        "keyboard_read_field" to ToolPolicyClass.PRIVILEGED,
        "keyboard_select_range" to ToolPolicyClass.PRIVILEGED,
        "keyboard_set_cursor" to ToolPolicyClass.PRIVILEGED,
        "keyboard_type" to ToolPolicyClass.PRIVILEGED,
        "keystore_decrypt" to ToolPolicyClass.PRIVILEGED,
        "keystore_delete_key" to ToolPolicyClass.PRIVILEGED,
        "keystore_encrypt" to ToolPolicyClass.PRIVILEGED,
        "keystore_generate_key" to ToolPolicyClass.PRIVILEGED,
        "keystore_list_keys" to ToolPolicyClass.READ_ONLY,
        "keystore_sign" to ToolPolicyClass.PRIVILEGED,
        // Verify uses the certificate's PUBLIC key + a public
        // signature check; no private key material is used.
        "keystore_verify" to ToolPolicyClass.READ_ONLY,
        "launch_activity" to ToolPolicyClass.WRITE_LOCAL,
        "launch_app" to ToolPolicyClass.WRITE_LOCAL,
        // A new file in Documents/Axon, made offline (batch 7).
        "make_document" to ToolPolicyClass.WRITE_LOCAL,
        "make_slides" to ToolPolicyClass.WRITE_LOCAL,
        "make_spreadsheet" to ToolPolicyClass.WRITE_LOCAL,
        "list_active_notifications" to ToolPolicyClass.READ_ONLY,
        "list_app_activities" to ToolPolicyClass.READ_ONLY,
        "list_call_log" to ToolPolicyClass.READ_ONLY,
        "list_contacts" to ToolPolicyClass.READ_ONLY,
        "list_files" to ToolPolicyClass.READ_ONLY,
        "list_granted_directories" to ToolPolicyClass.READ_ONLY,
        "list_installed_apps" to ToolPolicyClass.READ_ONLY,
        "list_jobs" to ToolPolicyClass.READ_ONLY,
        "list_recent_notifications" to ToolPolicyClass.READ_ONLY,
        "list_sensors" to ToolPolicyClass.READ_ONLY,
        "list_sms_inbox" to ToolPolicyClass.READ_ONLY,
        // Read-only IMAP: reads that leave the phone to his mail server (EXAMINE, BODY.PEEK).
        "email_list_unread" to ToolPolicyClass.REMOTE_READ,
        "email_search" to ToolPolicyClass.REMOTE_READ,
        "email_read" to ToolPolicyClass.REMOTE_READ,
        "list_ssh_hosts" to ToolPolicyClass.READ_ONLY,
        "list_storage_volumes" to ToolPolicyClass.READ_ONLY,
        "list_zip_contents" to ToolPolicyClass.READ_ONLY,
        "long_press" to ToolPolicyClass.PRIVILEGED,
        "mcp_add" to ToolPolicyClass.WRITE_LOCAL,
        "mcp_delete" to ToolPolicyClass.WRITE_LOCAL,
        "mcp_get" to ToolPolicyClass.READ_ONLY,
        "mcp_list" to ToolPolicyClass.READ_ONLY,
        "mcp_list_tools" to ToolPolicyClass.READ_ONLY,
        "mcp_set_enabled" to ToolPolicyClass.WRITE_LOCAL,
        "mcp_set_tool_approval" to ToolPolicyClass.WRITE_LOCAL,
        "mcp_test" to ToolPolicyClass.REMOTE_READ,
        "mcp_update" to ToolPolicyClass.WRITE_LOCAL,
        "memory_search" to ToolPolicyClass.READ_ONLY,
        // M5 - listing the owner's open loops is a read; its add and close actions ask through the
        // tool's own per-call check (termux_read_file pattern), and are refused unattended there.
        "commitments" to ToolPolicyClass.READ_ONLY,
        "memory_tool" to ToolPolicyClass.WRITE_LOCAL,
        "move_file" to ToolPolicyClass.WRITE_LOCAL,
        "nfc_read_tag" to ToolPolicyClass.READ_ONLY,
        "nfc_write_tag" to ToolPolicyClass.WRITE_LOCAL,
        "notification_action_click" to ToolPolicyClass.WRITE_LOCAL,
        "notification_reply" to ToolPolicyClass.WRITE_LOCAL,
        "notification_status" to ToolPolicyClass.READ_ONLY,
        "open_file" to ToolPolicyClass.WRITE_LOCAL,
        "open_url" to ToolPolicyClass.WRITE_LOCAL,
        // Opens the system WiFi screen; it is UI navigation, not a read.
        "open_wifi_settings" to ToolPolicyClass.WRITE_LOCAL,
        "pause_job" to ToolPolicyClass.WRITE_LOCAL,
        "pause_media" to ToolPolicyClass.WRITE_LOCAL,
        "play_media" to ToolPolicyClass.WRITE_LOCAL,
        "post_notification" to ToolPolicyClass.WRITE_LOCAL,
        "read_file" to ToolPolicyClass.READ_ONLY,
        "read_sensor" to ToolPolicyClass.READ_ONLY,
        "read_window_tree" to ToolPolicyClass.READ_ONLY,
        "recent_chats" to ToolPolicyClass.READ_ONLY,
        // Draws a chart in the chat from numbers the model gives; nothing leaves the phone.
        "render_chart" to ToolPolicyClass.READ_ONLY,
        "record_audio" to ToolPolicyClass.PRIVILEGED,
        "resume_job" to ToolPolicyClass.WRITE_LOCAL,
        "resume_media" to ToolPolicyClass.WRITE_LOCAL,
        "run_js" to ToolPolicyClass.PRIVILEGED,
        "save_ssh_host" to ToolPolicyClass.WRITE_LOCAL,
        "scan_media" to ToolPolicyClass.WRITE_LOCAL,
        "schedule_job" to ToolPolicyClass.WRITE_LOCAL,
        "edit_job" to ToolPolicyClass.WRITE_LOCAL,
        "scrape_web" to ToolPolicyClass.REMOTE_READ,
        "scroll" to ToolPolicyClass.PRIVILEGED,
        "search_contacts" to ToolPolicyClass.READ_ONLY,
        "search_sms" to ToolPolicyClass.READ_ONLY,
        "search_web" to ToolPolicyClass.REMOTE_READ,
        "seek_media" to ToolPolicyClass.WRITE_LOCAL,
        "send_email_intent" to ToolPolicyClass.WRITE_REMOTE,
        "send_sms" to ToolPolicyClass.WRITE_REMOTE,
        "send_sms_intent" to ToolPolicyClass.WRITE_REMOTE,
        // An alarm or a timer in his clock app (batch 8).
        "set_alarm" to ToolPolicyClass.WRITE_LOCAL,
        "set_brightness" to ToolPolicyClass.WRITE_LOCAL,
        "set_dnd" to ToolPolicyClass.WRITE_LOCAL,
        "set_ringer_mode" to ToolPolicyClass.WRITE_LOCAL,
        "set_timer" to ToolPolicyClass.WRITE_LOCAL,
        // Typing into the focused field is input injection,
        // the same class as keyboard_type.
        "set_text" to ToolPolicyClass.PRIVILEGED,
        "set_torch" to ToolPolicyClass.WRITE_LOCAL,
        "set_volume" to ToolPolicyClass.WRITE_LOCAL,
        "set_wallpaper" to ToolPolicyClass.WRITE_LOCAL,
        "share" to ToolPolicyClass.WRITE_LOCAL,
        "shizuku_exec" to ToolPolicyClass.PRIVILEGED,
        "show_image" to ToolPolicyClass.WRITE_LOCAL,
        "show_location_on_map" to ToolPolicyClass.WRITE_LOCAL,
        "show_toast" to ToolPolicyClass.WRITE_LOCAL,
        "skill_get_content" to ToolPolicyClass.READ_ONLY,
        // Installing a skill is installing instructions + JS the assistant will trust.
        "skill_install_from_text" to ToolPolicyClass.PRIVILEGED,
        "skill_install_from_url" to ToolPolicyClass.PRIVILEGED,
        // A skill steers the model and its scripts run in Termux: both directions are privileged.
        "skill_import_from_termux" to ToolPolicyClass.PRIVILEGED,
        "skill_export_to_termux" to ToolPolicyClass.PRIVILEGED,
        "speech_to_text" to ToolPolicyClass.SPEND,
        "ssh_download" to ToolPolicyClass.WRITE_REMOTE,
        "ssh_exec" to ToolPolicyClass.WRITE_REMOTE,
        "ssh_exec_saved" to ToolPolicyClass.WRITE_REMOTE,
        "ssh_forget_host_key" to ToolPolicyClass.WRITE_LOCAL,
        "ssh_upload" to ToolPolicyClass.WRITE_REMOTE,
        "stop_media" to ToolPolicyClass.WRITE_LOCAL,
        "subagent_cancel" to ToolPolicyClass.PRIVILEGED,
        "subagent_dispatch" to ToolPolicyClass.PRIVILEGED,
        // The room board. Both are local: no network, no device state.
        // Unclassified tools fail closed, which would put an approval card in front of every board
        // read and make the board unusable.
        "room_task" to ToolPolicyClass.WRITE_LOCAL,
        "room_board" to ToolPolicyClass.READ_ONLY,
        "room_claims" to ToolPolicyClass.WRITE_LOCAL,
        // Starts a sub-agent with the assistant's tools - the same class as subagent_dispatch.
        "room_delegate" to ToolPolicyClass.PRIVILEGED,
        // A room member staying quiet (optionally with an emoji): it reads and changes nothing, the
        // room reads the call itself, so it needs no effect readback.
        "room_pass" to ToolPolicyClass.READ_ONLY,
        "subagent_get" to ToolPolicyClass.READ_ONLY,
        "subagent_list" to ToolPolicyClass.READ_ONLY,
        "swipe" to ToolPolicyClass.PRIVILEGED,
        "take_photo" to ToolPolicyClass.PRIVILEGED,
        "take_screenshot" to ToolPolicyClass.PRIVILEGED,
        "tap" to ToolPolicyClass.PRIVILEGED,
        "telegram_add_whitelist" to ToolPolicyClass.WRITE_REMOTE,
        "telegram_delete_commands" to ToolPolicyClass.WRITE_REMOTE,
        "telegram_disable" to ToolPolicyClass.WRITE_REMOTE,
        "telegram_enable" to ToolPolicyClass.WRITE_REMOTE,
        // Reading the configured command list is a local settings read.
        "telegram_get_commands" to ToolPolicyClass.READ_ONLY,
        "telegram_remove_whitelist" to ToolPolicyClass.WRITE_REMOTE,
        "telegram_send_document" to ToolPolicyClass.WRITE_REMOTE,
        "telegram_send_message" to ToolPolicyClass.WRITE_REMOTE,
        "telegram_send_photo" to ToolPolicyClass.WRITE_REMOTE,
        "telegram_set_assistant" to ToolPolicyClass.WRITE_REMOTE,
        "telegram_set_commands" to ToolPolicyClass.WRITE_REMOTE,
        "telegram_set_default_chat" to ToolPolicyClass.WRITE_REMOTE,
        "telegram_set_token" to ToolPolicyClass.WRITE_REMOTE,
        "telegram_status" to ToolPolicyClass.READ_ONLY,
        // 2026-10-29 P4 - reading the record of work the agent already did is not a new
        // privilege; stopping it is a write to the local machine (and only to agent-started work).
        "exec_jobs_list" to ToolPolicyClass.READ_ONLY,
        "exec_job_read" to ToolPolicyClass.READ_ONLY,
        "exec_job_stop" to ToolPolicyClass.WRITE_LOCAL,
        "termux_run_command" to ToolPolicyClass.PRIVILEGED,
        // Termux file tools: reading is a read of the local machine; writing and editing can
        // plant a script Termux later runs, so they sit with the shell tools.
        "termux_read_file" to ToolPolicyClass.READ_ONLY,
        "termux_write_file" to ToolPolicyClass.PRIVILEGED,
        "termux_edit_file" to ToolPolicyClass.PRIVILEGED,
        "termux_session_kill" to ToolPolicyClass.PRIVILEGED,
        "termux_session_list" to ToolPolicyClass.READ_ONLY,
        "termux_session_read" to ToolPolicyClass.READ_ONLY,
        "termux_session_send" to ToolPolicyClass.PRIVILEGED,
        "termux_session_start" to ToolPolicyClass.PRIVILEGED,
        // Deferred tool loading's meta-tool: activates schemas, has no device side effect.
        "tool_search" to ToolPolicyClass.READ_ONLY,
        "text_to_speech" to ToolPolicyClass.SPEND,
        "transcribe_audio_file" to ToolPolicyClass.SPEND,
        "trigger_job_now" to ToolPolicyClass.WRITE_LOCAL,
        "unzip_file" to ToolPolicyClass.WRITE_LOCAL,
        // Loading a skill body is a read that feeds the prompt; no side effect.
        "use_skill" to ToolPolicyClass.READ_ONLY,
        "verify_fingerprint" to ToolPolicyClass.PRIVILEGED,
        "vibrate" to ToolPolicyClass.WRITE_LOCAL,
        "video_generation_status" to ToolPolicyClass.READ_ONLY,
        "wake_screen" to ToolPolicyClass.WRITE_LOCAL,
        "web_extract" to ToolPolicyClass.REMOTE_READ,
        "web_fetch" to ToolPolicyClass.REMOTE_READ,
        "whisper_status" to ToolPolicyClass.READ_ONLY,
        "workflow_create" to ToolPolicyClass.WRITE_LOCAL,
        "workflow_delete" to ToolPolicyClass.WRITE_LOCAL,
        "workflow_get" to ToolPolicyClass.READ_ONLY,
        // Phase 3 - runs reads for real and stubs everything else.
        "workflow_dry_run" to ToolPolicyClass.REMOTE_READ,
        "workflow_list" to ToolPolicyClass.READ_ONLY,
        "workflow_run" to ToolPolicyClass.WRITE_LOCAL,
        "workflow_set_enabled" to ToolPolicyClass.WRITE_LOCAL,
        "workflow_update" to ToolPolicyClass.WRITE_LOCAL,
        "workspace_background_kill" to ToolPolicyClass.WRITE_LOCAL,
        "workspace_background_status" to ToolPolicyClass.READ_ONLY,
        "workspace_create_folder" to ToolPolicyClass.WRITE_LOCAL,
        "workspace_edit_file" to ToolPolicyClass.WRITE_LOCAL,
        // Reading workspace files is a pure read (the mutators
        // stay WRITE_LOCAL).
        "workspace_read_file" to ToolPolicyClass.READ_ONLY,
        "workspace_read_folder" to ToolPolicyClass.READ_ONLY,
        "workspace_run_background" to ToolPolicyClass.PRIVILEGED,
        "workspace_shell" to ToolPolicyClass.PRIVILEGED,
        "workspace_write_file" to ToolPolicyClass.WRITE_LOCAL,
        "write_binary_file" to ToolPolicyClass.WRITE_LOCAL,
        "write_text_file" to ToolPolicyClass.WRITE_LOCAL,
        "zip_files" to ToolPolicyClass.WRITE_LOCAL,
)

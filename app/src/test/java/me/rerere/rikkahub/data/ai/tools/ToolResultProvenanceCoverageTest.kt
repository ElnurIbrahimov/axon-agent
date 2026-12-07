package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.browser.BrowserToolDefaults
import me.rerere.rikkahub.data.ai.toolOutputIsError
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every result that can carry text someone else wrote gets an "untrusted content" header. The
 * map was hand-curated and its test only checked that the listed names exist, so shell output,
 * workspace files, calendar invites, NFC tags, imported skills and MCP listings reached the
 * model unlabelled. Every classified tool must now be either tagged or on the reviewed list
 * below: a new tool fails this test until someone decides.
 */
class ToolResultProvenanceCoverageTest {

    /** Tools reviewed as app-authored: their results are the app's own words, not a third party's. */
    private val reviewedAppAuthored = setOf(
        "ask_user", "batch_copy", "batch_delete", "batch_move", "browser_done",
        // A new event answers with what the model itself gave (title, times) and the calendar's name.
        "calendar_add_event",
        "check_app_updates", "check_token_usage", "click_node", "copy_file",
        "create_calendar_event", "create_contact", "create_directory", "delete_file",
        "delete_job", "delete_ssh_host", "dismiss_notification", "download_file", "edit_image",
        "edit_job", "eval_javascript", "exec_job_stop", "exec_jobs_list",
        "external_automation_add_trusted_package", "external_automation_remove_trusted_package",
        "external_automation_set_enabled", "external_automation_status", "generate_bug_report",
        "generate_image", "generate_music", "generate_video", "get_audio_info",
        "get_battery_status", "get_brightness", "get_location", "get_media_status",
        "get_storage_info", "get_telephony_info", "get_time_info", "get_volume", "get_weather",
        "get_wifi_info", "global_action", "grant_directory_access", "keyboard_clear",
        "keyboard_delete", "keyboard_editor_info", "keyboard_press_key",
        "keyboard_select_range", "keyboard_set_cursor", "keyboard_type", "keystore_decrypt",
        "keystore_delete_key", "keystore_encrypt", "keystore_generate_key",
        "keystore_list_keys", "keystore_sign", "keystore_verify", "launch_activity",
        "launch_app", "list_app_activities", "list_granted_directories", "list_installed_apps",
        "list_jobs", "list_sensors", "list_ssh_hosts", "list_storage_volumes", "long_press",
        // The document makers answer with what the app made ({path, uri, mime, bytes}, or an
        // error code and the app's own words), never text someone else wrote. render_chart's
        // save_png likewise only adds the app's {saved: …} or save_error.
        "make_document", "make_slides", "make_spreadsheet",
        "mcp_add", "mcp_delete", "mcp_get", "mcp_list", "mcp_set_enabled",
        "mcp_set_tool_approval", "mcp_update", "memory_tool", "move_file", "nfc_write_tag",
        "notification_action_click", "notification_reply", "notification_status", "open_file",
        "open_url", "open_wifi_settings", "pause_job", "pause_media", "play_media",
        "post_notification", "read_sensor", "record_audio", "render_chart", "resume_job",
        "resume_media", "room_claims", "room_delegate", "room_task", "save_ssh_host",
        // Staying quiet answers only {"ok":true}, and the turn ends before anyone reads it.
        "room_pass",
        "scan_media", "schedule_job", "scroll", "seek_media", "send_email_intent", "send_sms",
        "send_sms_intent", "set_brightness", "set_dnd", "set_ringer_mode", "set_text",
        "set_torch", "set_volume", "set_wallpaper", "share", "show_image",
        // The alarm clock tools answer with the app's own summary of what it asked the clock for.
        "set_alarm", "set_timer",
        "show_location_on_map", "show_toast", "skill_export_to_termux",
        "skill_import_from_termux", "skill_install_from_text", "skill_install_from_url",
        "speech_to_text", "ssh_download", "ssh_forget_host_key", "ssh_upload", "stop_media",
        "subagent_cancel", "subagent_list", "swipe", "take_photo",
        "tap", "telegram_add_whitelist", "telegram_delete_commands",
        "telegram_disable", "telegram_enable", "telegram_get_commands",
        "telegram_remove_whitelist", "telegram_send_document", "telegram_send_message",
        "telegram_send_photo", "telegram_set_assistant", "telegram_set_commands",
        "telegram_set_default_chat", "telegram_set_token", "telegram_status",
        "termux_edit_file", "termux_session_kill", "termux_session_list",
        "termux_write_file", "text_to_speech", "tool_search",
        "trigger_job_now", "unzip_file", "update_plan",
        // A bundled or owner-written skill is instructions the owner chose; an imported one
        // carries its own source line (ToolResultProvenance.importedSkillHeader).
        "use_skill", "verify_fingerprint", "vibrate",
        "video_generation_status", "wake_screen", "whisper_status", "workflow_create",
        "workflow_delete", "workflow_get", "workflow_list", "workflow_run",
        "workflow_set_enabled", "workflow_update", "workspace_background_kill",
        "workspace_create_folder", "workspace_edit_file", "workspace_run_background",
        "workspace_write_file", "write_binary_file", "write_text_file", "zip_files"
    )

    @Test
    fun `every tool is either tagged untrusted or reviewed as app-authored`() {
        val all = TOOL_POLICY_CLASSES.keys + BrowserToolDefaults.ALL_TOOLS
        val tagged = ToolResultProvenance.SOURCES.keys
        val undecided = all.filterNot { it in tagged || it in reviewedAppAuthored }
        val both = all.filter { it in tagged && it in reviewedAppAuthored }
        assertTrue("decide each of these: $undecided", undecided.isEmpty())
        assertTrue("tagged and reviewed at once: $both", both.isEmpty())
    }

    @Test
    fun `shell and workspace output is tagged`() {
        listOf("termux_run_command", "ssh_exec", "shizuku_exec", "workspace_shell", "exec_job_read", "calendar_query")
            .forEach { assertTrue(it, ToolResultProvenance.headerFor(it) != null) }
    }

    @Test
    fun `an error envelope behind the header still counts as an error`() {
        // The loop's no-progress classifier parsed the first text part as JSON, so every tagged
        // tool's failures looked like successes.
        val tagged = ToolResultProvenance.annotate(
            "termux_run_command",
            listOf(UIMessagePart.Text("""{"error":"permission_denied"}""")),
        )
        assertTrue(toolOutputIsError(tagged))
    }
}

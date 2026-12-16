package me.rerere.rikkahub.ui

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import me.rerere.rikkahub.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

/**
 * B7c - Rooms and Teams are one Crew in the words he reads. The reworded strings are English only
 * (design §7): a translation of the old words would show "room" or "team" again, so every locale
 * reads the English, and no reworded English string says room, team, teammate or sub-agent (nor host for the lead).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrewStringsTest {

    private val reworded = listOf(
        R.string.room_drawer_section, R.string.room_drawer_new, R.string.room_drawer_show_all, R.string.room_drawer_off,
        R.string.room_settings_title, R.string.room_end_room, R.string.room_resume, R.string.room_message_placeholder,
        R.string.room_budget_used, R.string.room_budget_desc, R.string.room_model_here, R.string.room_model_in_room,
        R.string.room_choose_model_first, R.string.room_create_purpose, R.string.room_create_action, R.string.room_create_hint,
        R.string.room_create_host, R.string.room_make_host, R.string.room_host_badge, R.string.room_kind_work_room,
        R.string.room_kind_work_desc, R.string.room_kind_work_room_desc, R.string.room_team_title, R.string.room_team_run_proposal,
        R.string.room_template_research_desc, R.string.room_new_agent_role, R.string.assistant_page_room_role,
        R.string.assistant_page_room_role_desc, R.string.room_busy_try_after_round, R.string.room_decide_title,
        R.string.notification_room_replied, R.string.today_rooms, R.string.ideas_origin_room, R.string.subagent_team_title,
        R.string.subagent_team_of, R.string.subagent_team_running_title, R.string.subagent_team_finished,
        R.string.subagent_team_couldnt_start, R.string.subagent_team_approval_team, R.string.subagent_team_approval_single,
        R.string.subagent_team_member_fallback, R.string.subagent_result_chip_title, R.string.subagent_log_read_only,
        R.string.subagent_roster_add_label, R.string.subagent_roster_empty, R.string.subagent_roster_new_name,
        R.string.subagent_roster_name_taken, R.string.subagent_roster_sheet_add_title, R.string.subagent_roster_add_named,
        R.string.subagent_roster_add_action, R.string.subagent_roster_team_of, R.string.subagent_roster_removed,
        R.string.subagent_roster_save_failed, R.string.setting_page_sub_agents, R.string.setting_page_sub_agents_desc,
        R.string.doctor_fix_open_subagents, R.string.doctor_check_subagent_rosters, R.string.doctor_detail_no_subagents,
        R.string.runs_kind_subagent, R.string.runs_empty, R.string.assistant_page_local_tools_sub_agents_title,
        R.string.assistant_page_local_tools_preset_everything_desc, R.string.assistant_page_memory_extraction_desc,
        R.string.setting_page_tool_approvals_yolo_dialog_body, R.string.setting_files_page_clean_range_description,
        R.string.setting_files_page_clean_confirm_range,
    )

    private val locales = listOf("ar", "ja", "ko-KR", "ru", "zh", "zh-TW")

    private fun inLocale(tag: String): Context {
        val app = RuntimeEnvironment.getApplication()
        val config = Configuration(app.resources.configuration)
        config.setLocale(Locale.forLanguageTag(tag))
        return app.createConfigurationContext(config)
    }

    @Test
    fun `every reworded crew string reads the English in every locale`() {
        val en = inLocale("en")
        locales.forEach { tag ->
            val there = inLocale(tag)
            reworded.forEach { id ->
                assertEquals("$tag ${en.resources.getResourceEntryName(id)}", en.getString(id), there.getString(id))
            }
            // Unformatted: a locale writes the number in its own digits (Arabic does).
            assertEquals(
                "$tag room_create_cost",
                en.resources.getQuantityText(R.plurals.room_create_cost, 3).toString(),
                there.resources.getQuantityText(R.plurals.room_create_cost, 3).toString(),
            )
        }
    }

    @Test
    fun `the reworded English says crew, never room, team, teammate or sub-agent`() {
        val en = inLocale("en")
        val old = Regex("(?i)\\b(rooms?|teams?|teammates?|sub-agents?)\\b")
        reworded.forEach { id ->
            val text = en.getString(id)
            assertFalse("${en.resources.getResourceEntryName(id)}: $text", old.containsMatchIn(text))
        }
        // A crew chat is led; "host" stays only where it means a server (the YOLO warning's remote hosts).
        listOf(R.string.room_create_host, R.string.room_make_host, R.string.room_host_badge, R.string.room_budget_used, R.string.room_create_hint)
            .forEach { id -> assertFalse(en.getString(id), Regex("(?i)\\bhosts?\\b").containsMatchIn(en.getString(id))) }
        assertFalse(old.containsMatchIn(en.resources.getQuantityString(R.plurals.room_create_cost, 1, 1)))
        assertEquals("Crew", en.getString(R.string.room_drawer_section))
        assertEquals("Crew task", en.getString(R.string.room_team_title))
        assertEquals("Bring the crew in", en.getString(R.string.room_drawer_off))
    }
}

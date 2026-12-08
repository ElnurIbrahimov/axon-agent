package me.rerere.rikkahub.skills

import android.app.Application
import java.io.IOException
import me.rerere.rikkahub.data.ai.tools.TOOL_POLICY_CLASSES
import me.rerere.rikkahub.data.files.SkillManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A bundled skill that names a tool that does not exist sends the model hunting for it (the
 * morning briefing called `get_jobs_history` and promised an unread-email count no tool could
 * give). Every tool a bundled SKILL.md declares in `allowed-tools:` or calls as `` `name(…` ``
 * must be registered, or be listed here as optional: a tool a later batch adds, which the skill
 * may name early because it answers "not set up" until he configures it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BundledSkillToolNamesTest {

    private val known: Set<String> by lazy { TOOL_POLICY_CLASSES.keys }

    /** Tools a later batch adds; none now (the mail tools arrived in batch 6). */
    private val optional = emptySet<String>()

    /** Skill folder name to its SKILL.md text. */
    private val skills: Map<String, String> by lazy {
        val assets = RuntimeEnvironment.getApplication().assets
        val entries = assets.list("default-skills").orEmpty()
        // Robolectric lists every file under the folder ("morning-briefing/SKILL.md"); a device
        // lists the skill folders themselves.
        val skillFiles = if (entries.any { '/' in it }) {
            entries.filter { it.endsWith("/SKILL.md") }
        } else {
            entries.map { "$it/SKILL.md" }
        }
        skillFiles.mapNotNull { path ->
            try {
                path.substringBefore('/') to assets.open("default-skills/$path").bufferedReader().use { it.readText() }
            } catch (e: IOException) {
                null // a folder with no SKILL.md names no tools
            }
        }.toMap()
    }

    private fun namedTools(skill: String): Set<String> {
        val allowed = Regex("(?m)^allowed-tools:(.*)$").find(skill)?.groupValues?.get(1).orEmpty()
            .split(' ', ',', '\t').map { it.trim() }.filter { it.isNotEmpty() }
        val calls = Regex("`([a-z][a-z0-9]*(?:_[a-z0-9]+)+)\\(").findAll(skill).map { it.groupValues[1] }
        return (allowed + calls).toSet()
    }

    @Test
    fun `every tool a bundled skill names exists or is listed as optional`() {
        assertTrue("found only ${skills.keys}", skills.size >= 9)
        val unknown = skills
            .mapValues { (_, text) -> namedTools(text) - known - optional }
            .filterValues { it.isNotEmpty() }
        assertTrue("bundled skills name tools that do not exist: $unknown", unknown.isEmpty())
    }

    @Test
    fun `the retired demo skills are no longer bundled`() {
        // The start-up pass removes seeded copies of these; shipping one again would fight it.
        val shipped = skills.keys intersect SkillManager.RETIRED_BUNDLED_SKILLS
        assertTrue("retired skills still bundled: $shipped", shipped.isEmpty())
        assertTrue("the mood tracker stays: the document engine loads its chart library", "mood-tracker" in skills)
    }

    @Test
    fun `the morning briefing uses the real calendar, weather and job tools and the mail tools for email`() {
        val briefing = skills.getValue("morning-briefing")
        val tools = namedTools(briefing)

        listOf("calendar_query", "get_weather", "get_job_history", "email_list_unread").forEach { tool ->
            assertTrue("$tool missing from the briefing's tools: $tools", tool in tools)
        }
        assertFalse(briefing.contains("get_jobs_history"))
    }

    @Test
    fun `C2, the Termux recipes use the real session, file and broadcast tools`() {
        val recipes = skills.getValue("termux-recipes")
        val tools = namedTools(recipes)
        listOf("termux_run_command", "termux_session_start", "termux_session_kill", "read_file", "external_automation_status").forEach { tool ->
            assertTrue("$tool missing from the recipes' tools: $tools", tool in tools)
        }
        // The token is his to save; the skill never asks for it in a command or the chat.
        assertTrue(recipes.contains("~/.config/axon/token.key"))
        assertTrue(recipes.contains("run_job_broadcast"))
        // Fix round 1 (m9): the host grant is described as built: GET/HEAD reads and ssh login or
        // tunnel only, anything else asks; no claim it covers remote commands or "plain reads".
        assertTrue(recipes.contains("GET or HEAD"))
        assertTrue(recipes.contains("anything else asks", ignoreCase = true))
        assertFalse(recipes.contains("plain reads"))
        // Fix round 2: ssh and sessions always ask (the tunnel asks once per session), covered
        // reads run in a clean shell, and anything else since the grant pauses it.
        assertTrue(recipes.contains("asks once per session"))
        assertTrue(recipes.contains("clean shell"))
        assertFalse(recipes.contains("ssh` login or `-L` tunnel to it with no remote command"))
    }
}

package me.rerere.rikkahub.data.ai.tools

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The agent's operating manual names tools; a wrong name (SOUL.md said `ssh_save_host` for
 * `save_ssh_host`) sends the model hunting for a tool that does not exist. Every tool named in
 * SOUL.md (backticked snake_case) and every tool entry in TOOLS.md (`- **`name`**`) must be a
 * registered tool.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgentCoreDocToolNamesTest {

    private fun asset(name: String): String =
        RuntimeEnvironment.getApplication().assets.open("default-skills/agent-core/$name")
            .bufferedReader().readText()

    private val known: Set<String> by lazy { TOOL_POLICY_CLASSES.keys }

    @Test
    fun `every tool SOUL names exists`() {
        val names = Regex("`([a-z][a-z0-9]*(?:_[a-z0-9]+)+)(?:\\(|`)").findAll(asset("SOUL.md"))
            .map { it.groupValues[1] }
            .toSet()
        assertTrue("SOUL.md names no tools?", names.isNotEmpty())
        val unknown = names - known
        assertTrue("SOUL.md names unknown tools: $unknown", unknown.isEmpty())
    }

    @Test
    fun `every tool entry in TOOLS exists`() {
        val names = Regex("\\*\\*`([a-z][a-z0-9_]*)`\\*\\*").findAll(asset("TOOLS.md"))
            .map { it.groupValues[1] }
            .filter { '_' in it }
            .toSet()
        assertTrue("TOOLS.md lists no tools?", names.isNotEmpty())
        val unknown = names - known
        assertTrue("TOOLS.md lists unknown tools: $unknown", unknown.isEmpty())
    }

    @Test
    fun `SOUL no longer tells the model to give up after one error or to paste recovery verbatim`() {
        val soul = asset("SOUL.md")
        assertFalse(soul.contains("three wasted dollars"))
        assertTrue(soul.contains("retry once with a real change"))
        assertFalse(asset("TOOLS.md").contains("paste it into your reply verbatim"))
    }
}

package me.rerere.rikkahub.subagent

import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.local.execTool
import me.rerere.rikkahub.data.ai.tools.local.ghostOf
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Telegram counts as headless (no in-app screen), so every sub-agent dispatch from it was
 * refused as "no_recursion". His own channels may dispatch; cron, workflows and automations,
 * which nobody watches, still may not.
 */
class SubAgentOwnerChannelTest {

    // Never reached: both calls below end at the tool's own checks.
    private val engine = ghostOf(SubAgentEngine::class.java)

    @Test
    fun `a dispatch from his own channel passes the recursion guard`() {
        val tool = subagentDispatchTool(engine, ToolInvocationContext(isHeadless = true, isOwnerChannel = true))

        val out = execTool(tool, "{}")

        assertFalse(out, out.contains("no_recursion"))
        assertTrue("it reaches the task check", out.contains("invalid_task"))
    }

    @Test
    fun `a dispatch from a run nobody watches is still refused`() {
        val tool = subagentDispatchTool(engine, ToolInvocationContext(isHeadless = true))

        assertTrue(execTool(tool, "{}").contains("no_recursion"))
    }
}

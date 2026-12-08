package me.rerere.rikkahub.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The agent pill floated over every other app for any turn with a tool step (planning,
 * searching) and could not be dismissed. Only steps that act on the screen bring it up now.
 */
class AgentPillTriggerTest {

    @Test
    fun `only steps that act on the screen bring up the agent pill`() {
        assertTrue(bringsUpAgentPill("tap"))
        assertTrue(bringsUpAgentPill("launch_app"))
        assertTrue(bringsUpAgentPill("keyboard_press_key"))
        assertFalse(bringsUpAgentPill("search_web"))
        assertFalse(bringsUpAgentPill("update_plan"))
        assertFalse(bringsUpAgentPill("workspace_shell"))
        assertFalse(bringsUpAgentPill("deep_research"))
    }
}

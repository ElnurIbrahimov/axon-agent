package me.rerere.rikkahub.service.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The approval notice may carry Approve only when what it approves is shown whole in it. */
class ShadeToolDecisionTest {

    @Test
    fun `a short single-line Termux command may be approved from the shade`() {
        assertTrue(shadeOffersToolDecision("termux_run_command", """{"command":"ls -la ~/proj"}"""))
    }

    @Test
    fun `a multi-line Termux command must be read in the app`() {
        assertFalse(shadeOffersToolDecision("termux_run_command", """{"command":"cd x\nrm -rf build"}"""))
    }

    @Test
    fun `a Termux file write must be read in the app`() {
        assertFalse(shadeOffersToolDecision("termux_write_file", """{"path":"~/.bashrc","text":"x"}"""))
    }

    @Test
    fun `a Termux command with a hidden character must be read in the app`() {
        val input = kotlinx.serialization.json.buildJsonObject {
            put("command", kotlinx.serialization.json.JsonPrimitive("ls" + 0x202E.toChar() + "x"))
        }
        assertFalse(shadeOffersToolDecision("termux_run_command", input.toString()))
    }

    @Test
    fun `a workspace command may be approved from the shade only as one short plain line`() {
        assertTrue(shadeOffersToolDecision("workspace_shell", """{"command":"ls -la"}"""))
        assertFalse(shadeOffersToolDecision("workspace_shell", """{"command":"ls ${"a ".repeat(150)}"}"""))
        assertFalse(shadeOffersToolDecision("workspace_shell", """{"command":"cd x\nrm -rf build"}"""))
        assertFalse(shadeOffersToolDecision("workspace_run_background", """{"command":"npm run dev"}"""))
    }

    @Test
    fun `other tools keep the existing rule`() {
        assertTrue(shadeOffersToolDecision("search_web", """{"query":"x"}"""))
        assertFalse(shadeOffersToolDecision("mcp_add", "{}"))
    }
}

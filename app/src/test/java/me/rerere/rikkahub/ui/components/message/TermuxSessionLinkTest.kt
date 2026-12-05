package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A Termux terminal step knows which session to open live; other tools link nowhere. */
class TermuxSessionLinkTest {

    private fun tool(name: String, input: String, output: String = "") = UIMessagePart.Tool(
        toolCallId = "c1",
        toolName = name,
        input = input,
        output = if (output.isEmpty()) emptyList() else listOf(UIMessagePart.Text(output)),
    )

    @Test
    fun `the session comes from the argument, or from what start returned`() {
        assertEquals("rk_build_1a2b3c4d", termuxSessionIdOf(tool("termux_session_send", """{"session_id":"rk_build_1a2b3c4d","text":"make"}""")))
        assertEquals("rk_9f8e7d6c", termuxSessionIdOf(tool("termux_session_start", """{"name":""}""", """{"success":true,"session_id": "rk_9f8e7d6c"}""")))
    }

    @Test
    fun `other tools and foreign ids do not link`() {
        assertNull(termuxSessionIdOf(tool("termux_run_command", """{"command":"ls"}""")))
        assertNull(termuxSessionIdOf(tool("termux_session_list", "{}", """{"sessions":[{"session_id":"rk_a"}]}""")))
        assertNull(termuxSessionIdOf(tool("termux_session_send", """{"session_id":"main"}""")))
    }
}

package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.scoreToolMatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the model is told before a call runs: almost-JSON arguments are repaired instead of
 * refused, only a genuinely cut-off call is told to split itself, the loop guard's tip fits the
 * tool, reflection gives up on setup problems, and tool_search ignores filler words.
 */
class ToolCallRecoveryTest {

    @Test
    fun `almost-JSON arguments are repaired`() {
        val trailing = repairToolArgsJson("""{"path": "/sdcard/a.txt", "lines": [1, 2,],}""")!!
        assertEquals("/sdcard/a.txt", Json.parseToJsonElement(trailing).jsonObject["path"]!!.jsonPrimitive.content)

        val single = repairToolArgsJson("{'query': 'weather'}")!!
        assertEquals("weather", Json.parseToJsonElement(single).jsonObject["query"]!!.jsonPrimitive.content)

    }

    @Test
    fun `open brackets are never closed - that would run a different, cut-off call`() {
        assertNull(repairToolArgsJson("""{"a": {"b": 1}"""))
        assertNull(repairToolArgsJson("""{"path": "~/n.md", "content": "x"""))
    }

    @Test
    fun `a repaired call is what the safety floor checks`() {
        val proposed = me.rerere.ai.ui.UIMessagePart.Tool(
            toolCallId = "c1",
            toolName = "termux_run_command",
            input = """{"command": "rm -rf /",}""",
        )
        val repaired = withRepairedInput(proposed)
        assertEquals("""{"command": "rm -rf /"}""", repaired.input)
        assertTrue(
            me.rerere.rikkahub.data.ai.tools.HardlineCommandGuard.checkTool(repaired.toolName, repaired.input) != null,
        )
        // A call that already parses, or that is not a fresh proposal, is left alone.
        val clean = proposed.copy(input = """{"command":"ls"}""")
        assertTrue(withRepairedInput(clean) === clean)
    }

    @Test
    fun `a call cut off inside a string is not repaired`() {
        assertNull(repairToolArgsJson("""{"message": "a long text that sto"""))
        assertTrue(toolArgsLookCutOff("""{"message": "a long text that sto"""))
    }

    @Test
    fun `a commas inside strings are left alone`() {
        val repaired = repairToolArgsJson("""{"text": "a, }", "n": 1,}""")!!
        assertEquals("a, }", Json.parseToJsonElement(repaired).jsonObject["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun `only a cut-off call is told to split itself`() {
        assertTrue(invalidToolArgsRecovery("""{"m": "unfinished""").contains("split"))
        val malformed = invalidToolArgsRecovery("""{m: oops}""")
        assertFalse(malformed.contains("split"))
        assertTrue(malformed.contains("valid JSON"))
    }

    @Test
    fun `the loop guard's tip fits the tool`() {
        assertTrue(loopGuardRecovery("click_node", 3).contains("selector"))
        assertTrue(loopGuardRecovery("termux_run_command", 3).contains("stderr"))
        assertTrue(loopGuardRecovery("memory_search", 3).contains("different words"))
        assertFalse(loopGuardRecovery("memory_search", 3).contains("Chrome"))
        assertTrue(loopGuardRecovery("web_fetch", 3).contains("identical arguments 3 time(s)"))
    }

    @Test
    fun `reflection gives up at once on a setup problem`() {
        assertEquals(
            "tap: AccessibilityService not active",
            ReflectionPolicy.setupBlocker(listOf("web_fetch: timeout", "tap: AccessibilityService not active")),
        )
        assertNull(ReflectionPolicy.setupBlocker(listOf("click_node: no_match")))
        val prompt = ReflectionPolicy.buildPrompt("u", "a", "click_node", "max_steps", listOf("click_node: no_match"))
        assertTrue(prompt.contains("Last tool errors:"))
        assertTrue(prompt.contains("- click_node: no_match"))
    }

    @Test
    fun `tool search ignores filler words and knows everyday names`() {
        fun tool(name: String, description: String = "") = Tool(name = name, description = description, execute = { emptyList() })
        val torch = tool("set_torch", "turn the flashlight on or off")
        assertTrue(scoreToolMatch("flashlight", tool("set_torch", "turns the torch")) > 0)
        // "turn on the" alone matches nothing.
        assertEquals(0, scoreToolMatch("on the", torch))
        assertTrue(scoreToolMatch("send a text", tool("send_sms", "send an sms")) > 0)
    }
}

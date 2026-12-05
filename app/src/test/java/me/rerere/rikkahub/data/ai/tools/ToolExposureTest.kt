package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tool-search round - pins the exposure contract for deferred tool loading. The security-
 * and correctness-relevant invariants are: pending calls are never hidden, order is
 * preserved, and the core set stays a curated, bounded list.
 */
class ToolExposureTest {

    private fun tool(name: String, description: String = "does $name things") =
        Tool(name = name, description = description, execute = { emptyList() })

    private fun toolList(vararg names: String) = names.map { tool(it) }

    @Test
    fun `exposure keeps core, activated, and pending tools in original order`() {
        val full = toolList("ask_user", "generate_image", "workspace_shell", "ssh_exec", "tap")
        val exposed = exposedTools(
            full = full,
            core = setOf("ask_user", "tap"),
            activated = setOf("generate_image"),
            pending = setOf("ssh_exec"),
        )
        assertEquals(
            listOf("ask_user", "generate_image", "ssh_exec", "tap"),
            exposed.map { it.name },
        )
    }

    @Test
    fun `pending names are never filtered even when not core or activated`() {
        val full = toolList("a_tool", "b_tool")
        val exposed = exposedTools(
            full = full,
            core = emptySet(),
            activated = emptySet(),
            pending = setOf("b_tool"),
        )
        assertEquals(listOf("b_tool"), exposed.map { it.name })
    }

    @Test
    fun `hidden tools are absent when nothing marks them`() {
        val full = toolList("ask_user", "ssh_exec")
        val exposed = exposedTools(full = full, core = setOf("ask_user"), activated = emptySet(), pending = emptySet())
        assertEquals(listOf("ask_user"), exposed.map { it.name })
    }

    @Test
    fun `core set stays curated and bounded`() {
        assertTrue("tool_search itself must be core", TOOL_SEARCH_NAME in CORE_TOOL_NAMES)
        // The Study was removed (2026-10-31); its tool must not ride every request.
        assertTrue("study_read" !in CORE_TOOL_NAMES)
        assertTrue("core set should not balloon", CORE_TOOL_NAMES.size in 12..28)
    }

    @Test
    fun `scoreToolMatch weights name hits over description hits`() {
        val named = tool("generate_image", "makes a picture")
        val described = tool("render", "generate an image from text")
        val query = "generate image"
        assertTrue(scoreToolMatch(query, named) > scoreToolMatch(query, described))
    }

    @Test
    fun `scoreToolMatch handles underscores, casing, and empty queries`() {
        assertEquals(0, scoreToolMatch("", tool("x")))
        assertTrue(scoreToolMatch("Workspace Shell", tool("workspace_shell", "runs shell commands")) > 0)
    }

    @Test
    fun `rankToolMatches caps results and orders deterministically on ties`() {
        val full = (1..20).map { tool("tool_$it", "handles item $it") }
        val ranked = rankToolMatches("handles item", full, limit = 5)
        assertEquals(5, ranked.size)
        assertEquals("ties must break by name asc", ranked.map { it.name }, ranked.map { it.name }.sorted())
    }

    // ---- F5 - activations come from the conversation itself ----

    private fun call(name: String, output: String = "{}") = me.rerere.ai.ui.UIMessagePart.Tool(
        toolCallId = "c-$name",
        toolName = name,
        input = "{}",
        output = listOf(me.rerere.ai.ui.UIMessagePart.Text(output)),
    )

    @Test
    fun `tools the chat called or a search made available stay activated, core names excluded`() {
        val search = call(
            TOOL_SEARCH_NAME,
            """{"query":"torch","tools":[{"name":"set_torch","status":"available_now"},{"name":"set_volume","status":"cap_reached"}]}""",
        )
        val history = listOf(
            me.rerere.ai.ui.UIMessage.user("turn the torch on"),
            me.rerere.ai.ui.UIMessage(role = me.rerere.ai.core.MessageRole.ASSISTANT, parts = listOf(search, call("set_torch"), call("search_web"))),
            me.rerere.ai.ui.UIMessage(role = me.rerere.ai.core.MessageRole.ASSISTANT, parts = listOf(call("generate_image"))),
        )
        assertEquals(setOf("set_torch", "generate_image"), activationsFromHistory(history))
    }

    @Test
    fun `the same history gives the same set in the same order every time`() {
        val history = listOf(
            me.rerere.ai.ui.UIMessage(role = me.rerere.ai.core.MessageRole.ASSISTANT, parts = (1..50).map { call("tool_$it") }),
        )
        val first = activationsFromHistory(history, limit = 10)
        assertEquals((41..50).map { "tool_$it" }, first.toList())
        assertEquals(first.toList(), activationsFromHistory(history, limit = 10).toList())
    }

    @Test
    fun `over the cap the most recently used stay, least recently used first`() {
        val history = listOf(
            me.rerere.ai.ui.UIMessage(
                role = me.rerere.ai.core.MessageRole.ASSISTANT,
                parts = listOf(call("tool_a"), call("tool_b"), call("tool_c"), call("tool_a")),
            ),
        )
        assertEquals(listOf("tool_c", "tool_a"), activationsFromHistory(history, limit = 2).toList())
    }

    @Test
    fun `argument names count toward a match`() {
        val withArgs = Tool(
            name = "send_report",
            description = "sends the weekly report",
            parameters = {
                me.rerere.ai.core.InputSchema.Obj(
                    properties = buildJsonObject {
                        put("recipient_email", buildJsonObject { put("type", "string") })
                    },
                )
            },
            execute = { emptyList() },
        )
        assertTrue(scoreToolMatch("email", withArgs) > 0)
    }

    @Test
    fun `case and accents are folded and words in other scripts are kept`() {
        assertEquals("sekil cek", foldForToolSearch("Şəkil Çək"))
        val az = tool("take_photo", "Şəkil çək: kamera ilə foto")
        assertTrue(scoreToolMatch("sekil", az) > 0)
        assertTrue(scoreToolMatch("ŞƏKİL", az) > 0)
        val ru = tool("take_screenshot", "Сделать снимок экрана")
        assertTrue(scoreToolMatch("Снимок экрана", ru) > 0)
    }
}

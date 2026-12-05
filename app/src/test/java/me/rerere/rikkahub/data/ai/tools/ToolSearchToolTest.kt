package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tool-search round - pins `tool_search` behavior: matches activate for the following
 * steps, repeats are idempotent, and activation is capped.
 */
class ToolSearchToolTest {

    private fun tool(name: String, description: String = "does $name things") =
        Tool(name = name, description = description, execute = { emptyList() })

    private fun query(q: String) = buildJsonObject { put("query", q) }

    private suspend fun Tool.run(q: String): String =
        (execute(query(q)).single() as UIMessagePart.Text).text

    @Test
    fun `search activates matches and reports them`() = runBlocking {
        val full = listOf(
            tool("generate_image", "generate an image from a prompt"),
            tool("ssh_exec", "run a command on a remote host"),
        )
        val activated = mutableSetOf<String>()
        val search = buildToolSearchTool(full, activated)
        val text = search.run("image")
        val obj = Json.parseToJsonElement(text).jsonObject
        assertEquals(1, obj["matched"]!!.jsonPrimitive.int)
        assertEquals(1, obj["newly_activated"]!!.jsonPrimitive.int)
        assertTrue("generate_image" in activated)
        assertTrue(text.contains("generate_image"))
    }

    @Test
    fun `repeat search does not double count already activated tools`() = runBlocking {
        val full = listOf(tool("generate_image", "generate an image from a prompt"))
        val activated = mutableSetOf<String>()
        val search = buildToolSearchTool(full, activated)
        search.run("image")
        val second = search.run("image").let { Json.parseToJsonElement(it).jsonObject }
        assertEquals(0, second["newly_activated"]!!.jsonPrimitive.int)
        assertEquals(1, activated.size)
    }

    @Test
    fun `activation is capped`() = runBlocking {
        val full = (1..60).map { tool("media_helper_$it", "media helper number $it") }
        val activated = mutableSetOf<String>()
        val search = buildToolSearchTool(full, activated)
        search.run("media helper")
        assertTrue(
            "activation must stay bounded, got ${activated.size}",
            activated.size <= MAX_ACTIVATED_TOOLS,
        )
    }

    @Test
    fun `empty match explains how to retry`() = runBlocking {
        val full = listOf(tool("ssh_exec", "run a command on a remote host"))
        val activated = mutableSetOf<String>()
        val search = buildToolSearchTool(full, activated)
        val obj = Json.parseToJsonElement(search.run("zzz nothing")).jsonObject
        assertEquals(0, obj["matched"]!!.jsonPrimitive.int)
        assertTrue(obj["hint"]!!.jsonPrimitive.content.contains("different keywords"))
        assertTrue(activated.isEmpty())
    }

    @Test
    fun `a full toolbox puts away the least recently used tool instead of activating nothing`() = runBlocking {
        val full = listOf(tool("generate_image", "generate an image from a prompt"))
        // Least recently used first, as the loop seeds it.
        val activated = (1..MAX_ACTIVATED_TOOLS).mapTo(LinkedHashSet()) { "old_tool_$it" }
        val search = buildToolSearchTool(full, activated)
        val obj = Json.parseToJsonElement(search.run("image")).jsonObject
        assertEquals(1, obj["newly_activated"]!!.jsonPrimitive.int)
        assertTrue("generate_image" in activated)
        assertTrue("old_tool_1" !in activated)
        assertEquals(MAX_ACTIVATED_TOOLS, activated.size)
        val status = obj["tools"]!!.jsonArray.single().jsonObject["status"]!!.jsonPrimitive.content
        assertEquals("available_now", status)
        assertEquals("old_tool_1", obj["put_away"]!!.jsonArray.single().jsonPrimitive.content)
    }

    @Test
    fun `a tool found again is the last to be put away`() = runBlocking {
        val full = listOf(
            tool("old_tool_1", "media helper"),
            tool("generate_image", "generate an image from a prompt"),
        )
        val activated = (1..MAX_ACTIVATED_TOOLS).mapTo(LinkedHashSet()) { "old_tool_$it" }
        val search = buildToolSearchTool(full, activated)
        search.run("media helper")
        search.run("image")
        assertTrue("old_tool_1" in activated)
        assertTrue("old_tool_2" !in activated)
    }

    @Test
    fun `core tools take no slot and still read as available`() = runBlocking {
        val full = listOf(tool("search_web", "search the web for pages"))
        val activated = mutableSetOf<String>()
        val search = buildToolSearchTool(full, activated)
        val obj = Json.parseToJsonElement(search.run("search web")).jsonObject
        assertTrue(activated.isEmpty())
        assertEquals("available_now", obj["tools"]!!.jsonArray.single().jsonObject["status"]!!.jsonPrimitive.content)
    }
}

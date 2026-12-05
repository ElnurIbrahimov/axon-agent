package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebExtractToolTest {

    @Test
    fun `tool is named web_extract and defaults to article`() {
        val tool = webExtractTool(OkHttpClient())

        assertEquals("web_extract", tool.name)
        assertTrue(tool.description.contains("article"))
    }

    @Test
    fun `description steers away from raw markup`() {
        val tool = webExtractTool(OkHttpClient())

        assertTrue(tool.description.lowercase().contains("readable"))
    }

    private fun invoke(tool: Tool, args: String) = runBlocking {
        Json.parseToJsonElement(
            (tool.execute(Json.parseToJsonElement(args)) as List<*>)
                .filterIsInstance<UIMessagePart.Text>()
                .first().text,
        ).jsonObject
    }

    @Test
    fun `render mode uses the seam and returns the rendered text`() {
        val tool = webExtractTool(
            OkHttpClient(),
            renderFallback = { url -> "Rendered: $url" },
        )

        val env = invoke(tool, """{"url":"https://example.com/app","render":true}""")

        assertEquals(true, env["render"]!!.jsonPrimitive.boolean)
        assertEquals(200, env["status"]!!.jsonPrimitive.int)
        assertEquals("Rendered: https://example.com/app", env["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun `render truncation is reported`() {
        val tool = webExtractTool(
            OkHttpClient(),
            renderFallback = { "y".repeat(500) },
        )

        val env = invoke(tool, """{"url":"https://example.com/app","render":true,"max_chars":100}""")

        assertEquals(true, env["truncated"]!!.jsonPrimitive.boolean)
        assertEquals(100, env["text"]!!.jsonPrimitive.content.length)
    }

    @Test
    fun `render without a seam reports render_unavailable and never hits the network`() {
        val tool = webExtractTool(OkHttpClient())

        val env = invoke(tool, """{"url":"https://example.com/app","render":true}""")

        assertEquals("render_unavailable", env["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun `description names the render retry`() {
        val tool = webExtractTool(OkHttpClient())

        assertTrue(tool.description.contains("render:true"))
    }
}

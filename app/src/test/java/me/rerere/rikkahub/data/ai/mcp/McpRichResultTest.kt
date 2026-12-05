package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.AudioContent
import io.modelcontextprotocol.kotlin.sdk.types.BlobResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.EmbeddedResource
import io.modelcontextprotocol.kotlin.sdk.types.ResourceLink
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MCP results and schemas lost data: audio and file results went into the prompt as raw base64,
 * `structuredContent` was never read, and tool schemas dropped their `$defs`.
 */
class McpRichResultTest {

    private val base64 = "QUJD".repeat(30_000) // 120K chars, ~90 KB

    @Test
    fun `audio and file results become a short note, never their base64`() {
        val audio = mcpContentNote(AudioContent(data = base64, mimeType = "audio/wav"))
        assertTrue(audio, audio.contains("audio/wav") && audio.contains("87 KB"))
        assertFalse(audio.contains("QUJD"))

        val file = mcpContentNote(
            EmbeddedResource(resource = BlobResourceContents(blob = base64, uri = "file:///report.pdf", mimeType = "application/pdf")),
        )
        assertTrue(file, file.contains("file:///report.pdf") && file.contains("application/pdf"))
        assertFalse(file.contains("QUJD"))
        assertTrue(file.length < 200)
    }

    @Test
    fun `a text resource keeps its text and a link names its address`() {
        val text = mcpContentNote(
            EmbeddedResource(resource = TextResourceContents(text = "row 1\nrow 2", uri = "db://rows", mimeType = "text/csv")),
        )
        assertTrue(text, text.contains("db://rows") && text.contains("row 1\nrow 2"))

        val link = mcpContentNote(ResourceLink(name = "notes.md", uri = "file:///notes.md", mimeType = "text/markdown"))
        assertTrue(link, link.contains("notes.md") && link.contains("file:///notes.md") && link.contains("text/markdown"))
    }

    @Test
    fun `structured content is heard once`() {
        val structured = buildJsonObject {
            put("temperature", 21)
            put("city", "Baku")
        }
        val part = mcpStructuredContentPart(structured, texts = emptyList())
        assertNotNull(part)
        assertTrue(part!!.text, part.text.contains("\"city\":\"Baku\""))
        assertNull("no structured content, nothing added", mcpStructuredContentPart(null, emptyList()))
        assertNull(
            "the server already echoed it as text",
            mcpStructuredContentPart(structured, texts = listOf("{\"city\": \"Baku\", \"temperature\": 21}")),
        )
        assertNotNull(mcpStructuredContentPart(structured, texts = listOf("It is 21 degrees in Baku")))
    }

    @Test
    fun `schemas keep their definitions without switching known tools off`() {
        val properties = buildJsonObject {
            put("filter", buildJsonObject { put("\$ref", "#/\$defs/Filter") })
        }
        val defs = buildJsonObject { put("Filter", buildJsonObject { put("type", "object") }) }
        val withDefs = InputSchema.Obj(properties = properties, required = listOf("filter"), defs = defs)

        val encoded = Json.encodeToJsonElement(InputSchema.serializer(), withDefs).jsonObject
        assertEquals(defs, encoded["\$defs"])

        val storedBeforeUpdate = McpTool(enable = true, name = "search", description = "d", inputSchema = withDefs.copy(defs = null))
        val merged = mergeToolSpecs(listOf(storedBeforeUpdate), listOf(SyncedToolSpec("search", "d", withDefs))).single()
        assertTrue("the same tool, now with its definitions, stays on", merged.enable)
        assertEquals(withDefs, merged.inputSchema)

        val otherDefs = withDefs.copy(defs = buildJsonObject { put("Filter", buildJsonObject { put("type", "string") }) })
        assertFalse("definitions that change are a changed tool", sameToolSchema(withDefs, otherDefs))
    }
}

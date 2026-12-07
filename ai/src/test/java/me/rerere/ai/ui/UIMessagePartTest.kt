package me.rerere.ai.ui

import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UIMessagePartTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `server tool round trip preserves provider payload`() {
        val part: UIMessagePart = UIMessagePart.ServerTool(
            toolCallId = "srvtoolu_123",
            toolName = "web_search",
            input = buildJsonObject { put("query", "Kotlin serialization") },
            output = buildJsonArray {
                add(buildJsonObject {
                    put("url", "https://example.com")
                    put("encrypted_content", "encrypted")
                })
            },
            status = ServerToolStatus.COMPLETED,
            metadata = buildJsonObject { put("provider", "claude") },
        )

        val encoded = json.encodeToString(part)
        val encodedObject = json.parseToJsonElement(encoded).jsonObject
        val restored = json.decodeFromString<UIMessagePart>(encoded) as UIMessagePart.ServerTool

        assertEquals("server_tool", encodedObject["type"]?.jsonPrimitive?.content)
        assertEquals("completed", encodedObject["status"]?.jsonPrimitive?.content)
        assertEquals(part, restored)
        assertTrue(restored.isFinished)
    }

    @Test
    fun `server tool tracks in progress state`() {
        val part = UIMessagePart.ServerTool(
            toolCallId = "ws_123",
            toolName = "web_search",
            status = ServerToolStatus.IN_PROGRESS,
        )

        assertEquals(ServerToolStatus.IN_PROGRESS, part.status)
        assertFalse(part.isFinished)
    }

    @Test
    fun `the part types the web client draws are every part type there is`() {
        // The browser remote (web-ui/app/types/parts.ts and message-part.tsx) draws the nine
        // live types and shows the three retired ones as unsupported content. A new part type
        // fails here until the web client is taught to draw it.
        val sealed = UIMessagePart.serializer().descriptor
        val typeNames = sealed.getElementDescriptor(1).elementNames.toSet()

        assertEquals(
            setOf(
                "text", "image", "video", "audio", "document", "reasoning",
                "tool", "server_tool", "subagent_result",
                "search", "tool_call", "tool_result",
            ),
            typeNames,
        )
    }

    @Test
    fun `a sub-agent result carries the fields the web card reads`() {
        val part: UIMessagePart = UIMessagePart.SubAgentResult(
            runId = "run-7",
            label = "Leonie's trip notes",
            status = "SUCCEEDED",
            result = "Three trains leave before noon.",
        )

        val encoded = json.parseToJsonElement(json.encodeToString(part)).jsonObject

        assertEquals("subagent_result", encoded["type"]?.jsonPrimitive?.content)
        assertEquals("Leonie's trip notes", encoded["label"]?.jsonPrimitive?.content)
        assertEquals("SUCCEEDED", encoded["status"]?.jsonPrimitive?.content)
        assertEquals("Three trains leave before noon.", encoded["result"]?.jsonPrimitive?.content)
    }
}

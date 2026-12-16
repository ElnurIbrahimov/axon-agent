package me.rerere.rikkahub.data.ai.mcp.control

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * deep-10 04-F2 - pins the mcp_update preservation contract: an omitted headers argument
 * keeps the stored list, an explicit array replaces it, and the OAuth state is carried
 * into the rebuilt config. The tool itself is run against the app's real McpManager in
 * LocalToolsWiringTest.
 */
class McpUpdatePreservationTest {

    private val stored = listOf("Authorization" to "Bearer abc", "X-Api-Key" to "k")

    @Test
    fun `omitted headers argument keeps the stored list`() {
        assertEquals(stored, effectiveUpdateHeaders(null, stored))
    }

    @Test
    fun `json-null headers argument keeps the stored list`() {
        assertEquals(stored, effectiveUpdateHeaders(JsonNull, stored))
    }

    @Test
    fun `explicit empty array replaces with empty`() {
        assertEquals(emptyList<Pair<String, String>>(), effectiveUpdateHeaders(buildJsonArray { }, stored))
    }

    @Test
    fun `explicit array replaces with parsed pairs`() {
        val provided = buildJsonArray {
            add(
                buildJsonObject {
                    put("name", "X-New")
                    put("value", "v")
                }
            )
        }
        assertEquals(listOf("X-New" to "v"), effectiveUpdateHeaders(provided, stored))
    }

    // That mcp_update itself keeps the stored headers and OAuth state: LocalToolsWiringTest, on the real tool.
}

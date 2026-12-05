package me.rerere.rikkahub.data.ai.mcp.control

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 04-F2 - pins the mcp_update preservation contract: an omitted headers argument
 * keeps the stored list, an explicit array replaces it, and the OAuth state is carried
 * into the rebuilt config. The call-site wiring is pinned at source level (the builders
 * themselves live behind a live McpManager, matching the repo's pure-function + pin
 * convention for tool factories).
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

    @Test
    fun `update carries the stored oauth state and header fallback`() {
        val src = java.io.File("src/main/java/me/rerere/rikkahub/data/ai/mcp/control/McpControlTools.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "mcp_update must preserve OAuth state",
            src.contains("oauth = old.commonOptions.oauth"),
        )
        assertTrue(
            "an omitted headers arg must fall back to the stored list",
            src.contains("effectiveUpdateHeaders(params[\"headers\"], old.commonOptions.headers)"),
        )
    }
}

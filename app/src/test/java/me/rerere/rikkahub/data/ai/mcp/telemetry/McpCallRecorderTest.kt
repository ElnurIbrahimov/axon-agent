package me.rerere.rikkahub.data.ai.mcp.telemetry

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.ai.mcp.McpStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class McpCallRecorderTest {

    // ---- digest ----

    @Test
    fun `digest redacts credential-shaped keys`() {
        val digest = McpCallRecorder.digest(
            buildJsonObject {
                put("apiKey", "sk-live-should-not-appear")
                put("query", "hello world")
            }
        )
        assertTrue(digest.contains("\"apiKey\":\"***\""))
        assertTrue(digest.contains("hello world"))
        assertTrue("secret must not leak", !digest.contains("sk-live"))
    }

    @Test
    fun `digest truncates long payloads at the cap with an ellipsis`() {
        val digest = McpCallRecorder.digest(buildJsonObject { put("data", "x".repeat(500)) })
        assertEquals(McpCallRecorder.DIGEST_MAX + 3, digest.length)
        assertTrue(digest.endsWith("..."))
    }

    @Test
    fun `digest leaves plain objects intact under the cap`() {
        val digest = McpCallRecorder.digest(buildJsonObject { put("q", "ok") })
        assertEquals("""{"q":"ok"}""", digest)
    }

    // ---- transitions ----

    private val a = Uuid.random()
    private val b = Uuid.random()
    private fun names(vararg pairs: Pair<Uuid, String>) = pairs.toMap()

    @Test
    fun `connected fires once per transition into connected`() {
        val idle = mapOf(a to McpStatus.Idle)
        val connected = mapOf(a to McpStatus.Connected)
        assertEquals(
            listOf(McpStatusTransitions.Event.Connected(a, "S")),
            McpStatusTransitions.diff(idle, connected, names(a to "S")),
        )
        assertEquals(emptyList<Any>(), McpStatusTransitions.diff(connected, connected, names(a to "S")))
    }

    @Test
    fun `reconnecting fires per attempt, not per identical state`() {
        val r1 = mapOf(a to McpStatus.Reconnecting(attempt = 1, maxAttempts = 3))
        val r2 = mapOf(a to McpStatus.Reconnecting(attempt = 2, maxAttempts = 3))
        assertEquals(
            listOf(McpStatusTransitions.Event.Reconnecting(a, "S")),
            McpStatusTransitions.diff(r1, r2, names(a to "S")),
        )
        assertEquals(emptyList<Any>(), McpStatusTransitions.diff(r2, r2, names(a to "S")))
    }

    @Test
    fun `error fires on a new message only`() {
        val e1 = mapOf(a to McpStatus.Error("boom"))
        val e2 = mapOf(a to McpStatus.Error("boom"))
        val e3 = mapOf(a to McpStatus.Error("different"))
        assertEquals(
            listOf(McpStatusTransitions.Event.Errored(a, "S", "boom")),
            McpStatusTransitions.diff(emptyMap(), e1, names(a to "S")),
        )
        assertEquals(emptyList<Any>(), McpStatusTransitions.diff(e1, e2, names(a to "S")))
        assertEquals(
            listOf(McpStatusTransitions.Event.Errored(a, "S", "different")),
            McpStatusTransitions.diff(e1, e3, names(a to "S")),
        )
    }

    @Test
    fun `needs authorization and idle produce no events`() {
        assertEquals(emptyList<Any>(), McpStatusTransitions.diff(emptyMap(), mapOf(a to McpStatus.NeedsAuthorization), names(a to "S")))
        assertEquals(emptyList<Any>(), McpStatusTransitions.diff(emptyMap(), mapOf(a to McpStatus.Idle), names(a to "S")))
    }

    @Test
    fun `multiple servers diff independently and missing names default empty`() {
        val prev = mapOf(a to McpStatus.Idle)
        val now = mapOf(a to McpStatus.Connected, b to McpStatus.Error("x"))
        val events = McpStatusTransitions.diff(prev, now, names(a to "Alpha"))
        assertEquals(2, events.size)
        assertTrue(events.any { it is McpStatusTransitions.Event.Connected && it.name == "Alpha" })
        assertTrue(events.any { it is McpStatusTransitions.Event.Errored && it.serverId == b && it.name.isEmpty() })
    }
}

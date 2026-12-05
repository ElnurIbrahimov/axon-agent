package me.rerere.rikkahub.data.ai.mcp.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

class McpTelemetryStoreTest {

    private var now = 1_000L
    private var day = "2026-09-29"

    private fun newStore(file: File? = null): McpTelemetryStore {
        val dir = Files.createTempDirectory("mcp-telemetry").toFile()
        return McpTelemetryStore(
            file = file ?: File(dir, "mcp/telemetry.json"),
            clock = { now },
            today = { day },
        )
    }

    private val server = Uuid.random()

    @Test
    fun `recordCall updates server and tool aggregates`() {
        val store = newStore()
        store.recordCall(server, "Tavily", "search", ok = true, durationMs = 120)

        val snap = store.state.value
        val s = snap.servers.getValue(server.toString())
        assertEquals(1L, s.callCount)
        assertEquals(0L, s.failCount)
        assertEquals(1, s.callsToday)
        assertEquals(listOf(120L), s.latencyRingMs)

        val t = snap.tools.getValue("$server/search")
        assertEquals(1L, t.callCount)
        assertEquals(120L, t.avgMs)
        assertTrue(t.lastOk)

        val rec = snap.recentCalls.single()
        assertEquals("search", rec.toolName)
        assertEquals(120L, rec.durationMs)
        assertTrue(rec.ok)
    }

    @Test
    fun `failures are counted on both levels and kept in the record`() {
        val store = newStore()
        store.recordCall(server, "Tavily", "search", ok = false, durationMs = 40, error = "timeout")

        val snap = store.state.value
        assertEquals(1L, snap.servers.getValue(server.toString()).failCount)
        val tool = snap.tools.getValue("$server/search")
        assertEquals(1L, tool.failCount)
        assertFalse(tool.lastOk)
        assertEquals("timeout", snap.recentCalls.single().error)
    }

    @Test
    fun `latency ring is capped and drops the oldest sample`() {
        val store = newStore()
        repeat(120) { i -> store.recordCall(server, "S", "t", ok = true, durationMs = i.toLong()) }
        val ring = store.state.value.servers.getValue(server.toString()).latencyRingMs
        assertEquals(McpTelemetryStore.LATENCY_RING, ring.size)
        assertEquals(20L, ring.first())
        assertEquals(119L, ring.last())
    }

    @Test
    fun `recent calls ring is capped newest first`() {
        val store = newStore()
        repeat(205) { i -> store.recordCall(server, "S", "t", ok = true, durationMs = i.toLong()) }
        val calls = store.state.value.recentCalls
        assertEquals(McpTelemetryStore.RECENT_CALLS, calls.size)
        assertEquals(204L, calls.first().durationMs)
        assertEquals(5L, calls.last().durationMs)
    }

    @Test
    fun `callsToday resets when the local day rolls over`() {
        val store = newStore()
        store.recordCall(server, "S", "t", ok = true, durationMs = 1)
        store.recordCall(server, "S", "t", ok = true, durationMs = 1)
        day = "2026-09-30"
        store.recordCall(server, "S", "t", ok = true, durationMs = 1)

        val s = store.state.value.servers.getValue(server.toString())
        assertEquals(3L, s.callCount)
        assertEquals(1, s.callsToday)
        assertEquals("2026-09-30", s.callsTodayDate)
    }

    @Test
    fun `state survives a reload from disk`() {
        val dir = Files.createTempDirectory("mcp-telemetry-reload").toFile()
        val file = File(dir, "mcp/telemetry.json")
        val first = newStore(file)
        first.recordCall(server, "Tavily", "search", ok = true, durationMs = 90)
        first.recordConnected(server, "Tavily")

        val second = McpTelemetryStore(file = file, clock = { now }, today = { day })
        val s = second.state.value.servers.getValue(server.toString())
        assertEquals(1L, s.callCount)
        assertEquals(1, s.connectCount)
        assertEquals(1, second.state.value.recentCalls.size)
    }

    @Test
    fun `corrupt file boots empty without crashing`() {
        val dir = Files.createTempDirectory("mcp-telemetry-corrupt").toFile()
        val file = File(dir, "mcp/telemetry.json")
        file.parentFile?.mkdirs()
        file.writeText("{not json at all")

        val store = McpTelemetryStore(file = file, clock = { now }, today = { day })
        assertEquals(McpTelemetry.EMPTY, store.state.value)
        // And it recovers on the next write.
        store.recordCall(server, "S", "t", ok = true, durationMs = 5)
        assertEquals(1L, store.state.value.servers.getValue(server.toString()).callCount)
    }

    @Test
    fun `lifecycle counters record connects errors and reconnects`() {
        val store = newStore()
        store.recordConnected(server, "S")
        store.recordError(server, "S", "boom")
        store.recordReconnecting(server, "S")

        val s = store.state.value.servers.getValue(server.toString())
        assertEquals(1, s.connectCount)
        assertEquals(1, s.errorCount)
        assertEquals(1, s.reconnectCount)
        assertEquals("boom", s.lastErrorMessage)
        assertEquals(1_000L, s.lastErrorAt)
    }

    @Test
    fun `error message is truncated and digest passthrough`() {
        val store = newStore()
        val long = "e".repeat(500)
        store.recordCall(server, "S", "t", ok = false, durationMs = 1, error = long, argsDigest = "q=hello")

        val rec = store.state.value.recentCalls.single()
        assertEquals(McpTelemetryStore.ERROR_MAX, rec.error!!.length)
        assertEquals("q=hello", rec.argsDigest)
    }

    @Test
    fun `clear resets everything and persists`() {
        val dir = Files.createTempDirectory("mcp-telemetry-clear").toFile()
        val file = File(dir, "mcp/telemetry.json")
        val store = newStore(file)
        store.recordCall(server, "S", "t", ok = true, durationMs = 1)
        store.clear()

        assertEquals(McpTelemetry.EMPTY, store.state.value)
        val reloaded = McpTelemetryStore(file = file, clock = { now }, today = { day })
        assertEquals(McpTelemetry.EMPTY, reloaded.state.value)
    }

    @Test
    fun `p50 returns median and null for empty`() {
        assertNull(percentile50(emptyList()))
        assertEquals(3L, percentile50(listOf(5L, 1L, 3L)))
        assertEquals(3L, percentile50(listOf(4L, 1L, 2L, 3L))) // upper median: sorted[size / 2]
        assertEquals(7L, percentile50(listOf(7L)))
    }

    @Test
    fun `success ratio is null until transitions exist`() {
        val store = newStore()
        assertNull(store.state.value.servers[server.toString()]?.successRatio)
        store.recordConnected(server, "S")
        store.recordError(server, "S", "x")
        val s = store.state.value.servers.getValue(server.toString())
        assertEquals(0.5f, s.successRatio!!)
    }
}

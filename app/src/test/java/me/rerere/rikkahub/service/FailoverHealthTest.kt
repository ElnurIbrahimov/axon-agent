package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.telemetry.ProviderHealthRow
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

/** A failover skips past a fallback that keeps failing; the owner's order otherwise holds. */
class FailoverHealthTest {

    private val a = Uuid.random()
    private val b = Uuid.random()
    private val c = Uuid.random()

    private fun row(samples: Int, ok: Int) = ProviderHealthRow(
        provider = "OpenAI", model = "m", samples = samples, okSamples = ok,
        p50TtftMs = null, p95TtftMs = null, avgTotalMs = null,
    )

    @Test
    fun `a failing fallback moves to the back, others keep their order`() {
        val health = mapOf(a to row(10, 2), b to row(10, 9))
        assertEquals(listOf(b, c, a), orderByHealth(listOf(a, b, c)) { health[it] })
    }

    @Test
    fun `too few requests is not a record`() {
        val health = mapOf(a to row(HEALTH_MIN_SAMPLES - 1, 0))
        assertEquals(listOf(a, b), orderByHealth(listOf(a, b)) { health[it] })
    }
}

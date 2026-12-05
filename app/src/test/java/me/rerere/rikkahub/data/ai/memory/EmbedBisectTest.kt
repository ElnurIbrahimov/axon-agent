package me.rerere.rikkahub.data.ai.memory

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * One memory the embedding provider refuses (too long, rejected content) failed the whole
 * re-embedding batch on every pass, and since a batch is the first rows by id, no memory after
 * it was ever embedded again. A refused batch is now split until the refused row stands alone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EmbedBisectTest {

    private val rows = (1..10).map { "memory $it" }

    @Test
    fun `one refused memory no longer blocks the others`() = runBlocking {
        val embedded = mutableListOf<String>()
        val outcome = bisectEmbed(
            rows,
            maxCalls = 16,
            call = { batch ->
                require("memory 1" !in batch) { "400: input rejected" }
                batch.map { floatArrayOf(1f) }
            },
            onVectors = { batch, _ -> embedded += batch },
        )

        assertEquals(rows - "memory 1", embedded.sortedBy { it.removePrefix("memory ").toInt() })
        assertEquals(listOf("memory 1"), outcome.refused)
        assertTrue(outcome.succeeded > 0)
    }

    @Test
    fun `a provider that refuses everything makes a bounded number of calls`() = runBlocking {
        var calls = 0
        val outcome = bisectEmbed(
            rows,
            maxCalls = 16,
            call = { calls++; error("401: bad key") },
            onVectors = { _, _ -> error("nothing is stored") },
        )

        assertEquals(0, outcome.succeeded)
        assertTrue("calls=$calls", calls <= 16)
    }

    @Test
    fun `a timeout ends the pass without marking anything refused`() = runBlocking {
        var calls = 0
        val outcome = bisectEmbed(rows, maxCalls = 16, call = { calls++; null }, onVectors = { _, _ -> })

        assertEquals(1, calls)
        assertEquals(emptyList<String>(), outcome.refused)
    }
}

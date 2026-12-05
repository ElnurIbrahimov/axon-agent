package me.rerere.search.vertical

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class HostPacerTest {

    private var now = 1_000_000L
    private val waits = mutableListOf<Long>()

    // Records each wait and then waits until cancelled; the clock only moves when the test moves it.
    private val pacer = HostPacer(spacingMs = { 6_000L }, clock = { now }, sleep = { ms -> waits += ms; awaitCancellation() })

    @Test
    fun `the second caller doesn't wait for the slot a cancelled caller left`() = runBlocking {
        pacer.await("api.github.com")
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) { pacer.await("api.github.com") }
        assertEquals("booked the next slot", listOf(6_000L), waits)

        now += 1_000
        cancelled.cancelAndJoin()
        val next = launch(start = CoroutineStart.UNDISPATCHED) { pacer.await("api.github.com") }

        assertEquals("waits for the call that ran, not the cancelled one", listOf(6_000L, 5_000L), waits)
        next.cancelAndJoin()
    }

    @Test
    fun `a cancelled caller leaves a later caller's slot alone`() = runBlocking {
        pacer.await("api.github.com")
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) { pacer.await("api.github.com") }
        val later = launch(start = CoroutineStart.UNDISPATCHED) { pacer.await("api.github.com") }
        cancelled.cancelAndJoin()
        val third = launch(start = CoroutineStart.UNDISPATCHED) { pacer.await("api.github.com") }

        assertEquals(listOf(6_000L, 12_000L, 18_000L), waits)
        later.cancelAndJoin()
        third.cancelAndJoin()
    }
}

package me.rerere.rikkahub.service

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** The steps before a reply that do not depend on each other take as long as the slowest, not the sum. */
@OptIn(ExperimentalCoroutinesApi::class)
class InParallelTest {

    @Test
    fun `memory recall and tool building overlap`() = runTest {
        val (memories, tools) = inParallel(
            { delay(800); "memories" },
            { delay(1_000); "tools" },
        )
        assertEquals("memories" to "tools", memories to tools)
        assertEquals(1_000L, currentTime)
    }
}

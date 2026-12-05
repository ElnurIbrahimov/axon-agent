package me.rerere.rikkahub.data.timeline

import java.time.YearMonth
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** D-9 program Phase 9 - recap month math + aggregation truth tables. */
class RecapAggregatorTest {

    private val utc = ZoneId.of("UTC")

    @Test
    fun `shiftMonth walks months across year boundaries`() {
        assertEquals(YearMonth.of(2026, 1), shiftMonth(YearMonth.of(2025, 12), 1))
        assertEquals(YearMonth.of(2025, 12), shiftMonth(YearMonth.of(2026, 1), -1))
        assertEquals(YearMonth.of(2026, 4), shiftMonth(YearMonth.of(2026, 1), 3))
    }

    @Test
    fun `monthBounds is the local start-end interval`() {
        val (janStart, janEnd) = monthBounds(YearMonth.of(2026, 1), utc)
        assertEquals(1_767_225_600_000L, janStart) // 2026-01-01T00:00Z
        assertEquals(1_769_904_000_000L, janEnd)   // 2026-02-01T00:00Z
        assertEquals(31L * 24 * 60 * 60 * 1000, janEnd - janStart)
        val (febStart, _) = monthBounds(YearMonth.of(2026, 2), utc)
        assertEquals(janEnd, febStart)
    }

    @Test
    fun `isEmpty covers every fact`() {
        assertTrue(RecapFacts().isEmpty())
        assertFalse(RecapFacts(runsFailed = 1).isEmpty())
        assertFalse(RecapFacts(jobsFired = 2).isEmpty())
        assertFalse(RecapFacts(memories = 1).isEmpty())
    }

    @Test
    fun `collectRecap passes the month slice to every source and maps results`() = runBlocking {
        val calls = mutableListOf<Pair<String, Long>>()
        val sources = object : RecapSources {
            override suspend fun chats(startMs: Long, endMs: Long): Int { calls += "chats" to startMs; return 3 }
            override suspend fun memories(startMs: Long, endMs: Long): Int { calls += "memories" to startMs; return 5 }
            override suspend fun artifacts(startMs: Long, endMs: Long): Int { calls += "artifacts" to startMs; return 4 }
            override suspend fun researchRuns(startMs: Long, endMs: Long): Int { calls += "research" to startMs; return 1 }
            override suspend fun runs(startMs: Long, endMs: Long): Pair<Int, Int> { calls += "runs" to startMs; return 7 to 2 }
            override suspend fun commitmentsDone(startMs: Long, endMs: Long): Int { calls += "commitments" to startMs; return 6 }
            override suspend fun jobsFired(startMs: Long, endMs: Long): Int { calls += "jobs" to startMs; return 9 }
        }
        val recap = collectRecap(sources, YearMonth.of(2026, 1), utc)
        assertEquals(3, recap.chats)
        assertEquals(5, recap.memories)
        assertEquals(4, recap.artifacts)
        assertEquals(1, recap.researchRuns)
        assertEquals(7, recap.runsSucceeded)
        assertEquals(2, recap.runsFailed)
        assertEquals(6, recap.commitmentsDone)
        assertEquals(9, recap.jobsFired)
        assertEquals(7, calls.size)
        val (start, _) = monthBounds(YearMonth.of(2026, 1), utc)
        assertTrue(calls.all { it.second == start })
    }
}

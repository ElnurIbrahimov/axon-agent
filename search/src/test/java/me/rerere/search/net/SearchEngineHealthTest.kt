package me.rerere.search.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Ops round - engine health transitions: healthy -> degraded -> failing, reset on success. */
class SearchEngineHealthTest {

    @Test
    fun `success is healthy and failures escalate to failing`() {
        SearchEngineHealth.reset()

        SearchEngineHealth.recordSuccess("ddg", atMs = 1)
        assertEquals(SearchEngineHealth.State.HEALTHY, SearchEngineHealth.snapshots.value["ddg"]?.state)

        SearchEngineHealth.recordFailure("ddg", "rate-limited", atMs = 2)
        assertEquals(SearchEngineHealth.State.DEGRADED, SearchEngineHealth.snapshots.value["ddg"]?.state)
        assertEquals("rate-limited", SearchEngineHealth.snapshots.value["ddg"]?.lastReason)

        SearchEngineHealth.recordFailure("ddg", "rate-limited", atMs = 3)
        SearchEngineHealth.recordFailure("ddg", "rate-limited", atMs = 4)
        val failing = SearchEngineHealth.snapshots.value["ddg"]
        assertEquals(SearchEngineHealth.State.FAILING, failing?.state)
        assertEquals(3, failing?.consecutiveFailures)

        SearchEngineHealth.recordSuccess("ddg", atMs = 5)
        val healed = SearchEngineHealth.snapshots.value["ddg"]
        assertEquals(SearchEngineHealth.State.HEALTHY, healed?.state)
        assertEquals(0, healed?.consecutiveFailures)
        assertEquals(5L, healed?.lastOkAtMs)
    }

    @Test
    fun `engines are tracked independently and reset clears state`() {
        SearchEngineHealth.reset()
        SearchEngineHealth.recordSuccess("bing", atMs = 1)
        SearchEngineHealth.recordFailure("ddg", "unavailable", atMs = 2)

        assertEquals(SearchEngineHealth.State.HEALTHY, SearchEngineHealth.snapshots.value["bing"]?.state)
        assertEquals(SearchEngineHealth.State.DEGRADED, SearchEngineHealth.snapshots.value["ddg"]?.state)
        assertNull(SearchEngineHealth.snapshots.value["unknown"])

        SearchEngineHealth.reset()
        assertEquals(0, SearchEngineHealth.snapshots.value.size)
    }
}

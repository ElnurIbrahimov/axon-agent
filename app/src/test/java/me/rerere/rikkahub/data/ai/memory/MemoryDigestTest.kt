package me.rerere.rikkahub.data.ai.memory

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M23 - the weekly digest gates and the upkeep wiring. */
class MemoryDigestTest {

    @Test
    fun `digest fires on first run and weekly after that`() {
        val now = 1_000_000_000_000L
        assertTrue(memoryDigestDue(0L, now))
        assertFalse(memoryDigestDue(now - 1_000L, now))
        assertFalse(memoryDigestDue(now - MEMORY_DIGEST_INTERVAL_MS + 1, now))
        assertTrue(memoryDigestDue(now - MEMORY_DIGEST_INTERVAL_MS, now))
    }

    @Test
    fun `digest stays quiet when the store is clean`() {
        assertFalse(memoryDigestWorthNotifying(0, 0))
        assertTrue(memoryDigestWorthNotifying(1, 0))
        assertTrue(memoryDigestWorthNotifying(0, 2))
    }

    @Test
    fun `the daily upkeep suggests duplicates, scans conflicts and posts the digest`() {
        val service = java.io.File("src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        assertTrue(service.contains("suspend fun runDailyMemoryUpkeep()"))
        val upkeep = service.substringAfter("suspend fun runDailyMemoryUpkeep()").substringBefore("private fun postMemoryDigest(")
        // The scheduled pass never merges (it once deleted the owner's own facts): it only
        // counts likely duplicates for the weekly check-up and empties the bin.
        assertTrue(!upkeep.contains("consolidateDuplicates("))
        assertTrue(upkeep.contains("suggestDuplicates(scope)"))
        assertTrue(upkeep.contains("pruneTrash(now)"))
        assertTrue(service.contains("findSuspectedConflicts(scope)"))
        assertTrue(service.contains("postMemoryDigest("))
        // R5.7: it runs in the charging-and-idle maintenance worker, not at app start.
        val worker = java.io.File("src/main/java/me/rerere/rikkahub/data/db/DatabaseMaintenance.kt").readText().replace("\r\n", "\n")
        assertTrue(worker.contains("runDailyMemoryUpkeep()"))
    }
}

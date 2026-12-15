package me.rerere.rikkahub.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A chats database past 1 GiB used to end every backup for good; the ceiling follows free space now. */
class BackupSizeLimitsTest {

    private val gib = 1024L * 1024 * 1024

    @Test
    fun `a roomy phone lifts the ceiling past the fixed pair`() {
        val limits = BackupSizeLimits.forFreeSpace(usableBytes = 10 * gib, copies = 2)
        assertEquals(limits.entryBytes, limits.totalBytes)
        assertNull("a 1.5 GiB database backs up", backupArchiveLimitViolation(3, gib * 3 / 2, gib * 3 / 2, limits))
    }

    @Test
    fun `a phone with 2 GB free backs up an 800 MB database`() {
        val mib = 1024L * 1024
        // The archive and its encrypted copy share the cache; the database copy sits there while zipping.
        val budget = BackupExportBudget(BackupSizeLimits.forFreeSpace(usableBytes = 2 * gib, copies = 2))
        budget.add("settings.json", 2 * mib, compressible = true)
        budget.occupy("rikka_hub.db", 800 * mib)
        budget.add("rikka_hub.db", 800 * mib, compressible = true)
        budget.add("manifest.json", 1 * mib, compressible = true)
    }

    @Test
    fun `a nearly full phone stops before the disk fills, and says so`() {
        val mib = 1024L * 1024
        val budget = BackupExportBudget(BackupSizeLimits.forFreeSpace(usableBytes = 1 * gib, copies = 2))
        val stopped = runCatching {
            budget.occupy("rikka_hub.db", 800 * mib)
            budget.add("rikka_hub.db", 800 * mib, compressible = true)
        }.exceptionOrNull() as BackupTooLargeException
        assertEquals(NOT_ENOUGH_SPACE, stopped.reason)
        assertEquals(true, stopped.message?.startsWith("There is not enough free space"))
    }

    @Test
    fun `the database copy waiting in the cache counts too`() {
        val mib = 1024L * 1024
        // 1.4 GB of room: the zip (about 600 MB) fits one copy's share, but not beside the 1 GB database copy.
        val budget = BackupExportBudget(BackupSizeLimits.forFreeSpace(usableBytes = 1912 * mib, copies = 2))
        val stopped = runCatching {
            budget.occupy("rikka_hub.db", 1000 * mib)
            budget.add("rikka_hub.db", 1000 * mib, compressible = true)
        }.exceptionOrNull() as BackupTooLargeException
        assertEquals(NOT_ENOUGH_SPACE, stopped.reason)
    }

    @Test
    fun `media is counted at its full size`() {
        val mib = 1024L * 1024
        val budget = BackupExportBudget(BackupSizeLimits.forFreeSpace(usableBytes = 2 * gib, copies = 2))
        budget.add("videos/trip.mp4", 700 * mib)
        val stopped = runCatching { budget.add("videos/garden.mp4", 100 * mib) }.exceptionOrNull() as BackupTooLargeException
        assertEquals(NOT_ENOUGH_SPACE, stopped.reason)
    }
}

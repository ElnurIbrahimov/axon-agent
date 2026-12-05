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
    fun `a nearly full phone keeps the fixed ceilings`() {
        assertEquals(BackupSizeLimits.FIXED, BackupSizeLimits.forFreeSpace(usableBytes = 2 * gib, copies = 2))
        assertEquals("Backup entry is too large", backupArchiveLimitViolation(1, gib + 1, gib + 1))
    }
}

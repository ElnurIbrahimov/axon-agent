package me.rerere.rikkahub.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Security round pins: the untrusted-archive ceilings stageRestore and BackupBrowser
 * consult. Boundary values are exact; a -1 (unknown) entry size must not trip the cap
 * because ZipFile normally fills sizes but streamed archives may not.
 */
class BackupArchiveLimitsTest {

    @Test
    fun `a normal small archive passes`() {
        assertNull(backupArchiveLimitViolation(iteratedEntries = 10, entryBytes = 1024, totalBytes = 10_240))
    }

    @Test
    fun `too many entries are refused`() {
        assertEquals(
            "Backup archive has too many entries",
            backupArchiveLimitViolation(BACKUP_MAX_ENTRIES + 1, 1, 1),
        )
        assertNull(backupArchiveLimitViolation(BACKUP_MAX_ENTRIES, 1, 1))
    }

    @Test
    fun `a single oversized entry is refused`() {
        assertEquals(
            "Backup entry is too large",
            backupArchiveLimitViolation(1, BACKUP_MAX_ENTRY_BYTES + 1, 0),
        )
    }

    @Test
    fun `an oversized total is refused`() {
        assertEquals(
            "Backup archive is too large",
            backupArchiveLimitViolation(1, 1, BACKUP_MAX_TOTAL_BYTES + 1),
        )
    }

    @Test
    fun `an unknown entry size does not trip a cap`() {
        assertNull(backupArchiveLimitViolation(1, -1, 0))
    }
}

package me.rerere.rikkahub.data.sync

import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Restore refuses archives over 100,000 entries, 1 GiB per entry or 2 GiB in total, but export
 * wrote whatever there was: a large backup exported fine and then could never be restored. The
 * export now stops at the same limits, with a message saying what to leave out.
 */
class BackupExportBudgetTest {

    @Test
    fun `an export with more entries than restore accepts is refused`() {
        val budget = BackupExportBudget()
        repeat(BACKUP_MAX_ENTRIES) { budget.add("upload/$it", 1) }
        val error = assertThrows(IllegalStateException::class.java) { budget.add("upload/one-more", 1) }
        assertTrue(error.message, error.message!!.contains("could not be restored"))
    }

    @Test
    fun `an export larger than restore accepts is refused`() {
        val budget = BackupExportBudget()
        budget.add("upload/a.mp4", BACKUP_MAX_ENTRY_BYTES)
        budget.add("upload/b.mp4", BACKUP_MAX_ENTRY_BYTES)
        assertThrows(IllegalStateException::class.java) { budget.add("upload/c.txt", 1) }
    }

    @Test
    fun `a single entry larger than restore accepts is refused`() {
        assertThrows(IllegalStateException::class.java) {
            BackupExportBudget().add("videos/huge.mp4", BACKUP_MAX_ENTRY_BYTES + 1)
        }
    }
}

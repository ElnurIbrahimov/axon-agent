package me.rerere.rikkahub.data.sync.webdav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * audit/2026-10-29 9.2 - WebDAV retention ordering.
 *
 * `pruneOldBackups` keeps the newest [WebDavSync.MAX_REMOTE_BACKUPS] archives by sorting the list
 * newest-first and dropping the tail. The timestamp used to be `resource.lastModified ?: Instant
 * .EPOCH`, so a server that does not answer `getlastmodified` on PROPFIND made every archive look
 * epoch-old: the sort put ALL of them at the end, and the newest upload - the one the user just
 * made - was the first thing deleted.
 *
 * The age now comes from the server header, else from the timestamp the archive's own name carries
 * (`backup_yyyyMMdd_HHmmss_<id>.zip`), else from [Instant.MAX] (unknown age is never pruned:
 * deleting a good backup is worse than keeping an extra one).
 */
class WebDavBackupInstantTest {

    private fun stamp(minute: Int, second: Int = 0): String {
        val time = LocalDateTime.of(2026, 10, 29, 15, minute, second)
            .format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
        return time
    }

    private fun instantOf(minute: Int, second: Int = 0): Instant =
        LocalDateTime.of(2026, 10, 29, 15, minute, second)
            .atZone(ZoneId.systemDefault())
            .toInstant()

    @Test
    fun `the server header wins when present`() {
        val header = Instant.parse("2026-01-02T03:04:05Z")
        assertEquals(header, backupInstant(header, "backup_20261029_150000_aa.zip"))
    }

    @Test
    fun `a missing header falls back to the timestamp in the name`() {
        val name = "backup_${stamp(30)}_ab12cd.zip"
        assertEquals(instantOf(30), backupInstant(null, name))
    }

    @Test
    fun `an unparseable name is treated as newest, not as epoch`() {
        // The regression: EPOCH sorted last, i.e. first to be pruned.
        assertEquals(Instant.MAX, backupInstant(null, "backup_mystery.zip"))
        assertEquals(Instant.MAX, backupInstant(null, "backup_short.zip"))
    }

    @Test
    fun `a nameless-archive never becomes the prune victim`() {
        // The exact shape of the bug: one archive with a real timestamp and one the server could
        // not date. Sorted newest-first and pruned by drop(1), the unknown archive must survive.
        val dated = WebDavSeed("backup_${stamp(10)}_aa.zip", backupInstant(null, "backup_${stamp(10)}_aa.zip"))
        val undated = WebDavSeed("backup_mystery.zip", backupInstant(null, "backup_mystery.zip"))

        val survivors = listOf(dated, undated)
            .sortedByDescending { it.lastModified }
            .drop(1)

        assertEquals(listOf(dated.name), survivors.map { it.name })
    }

    @Test
    fun `a nameless archive outranks a genuinely old one`() {
        val old = WebDavSeed("backup_${stamp(0)}_old.zip", backupInstant(null, "backup_${stamp(0)}_old.zip"))
        val undated = WebDavSeed("backup_weird.zip", backupInstant(null, "backup_weird.zip"))
        val ordering = listOf(old, undated).sortedByDescending { it.lastModified }
        assertTrue("unknown age must sort first, so it is not pruned", ordering.first() == undated)
    }

    private data class WebDavSeed(val name: String, val lastModified: Instant)
}

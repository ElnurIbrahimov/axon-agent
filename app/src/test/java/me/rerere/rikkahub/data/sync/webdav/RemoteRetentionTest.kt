package me.rerere.rikkahub.data.sync.webdav

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

/**
 * WebDAV/S3 retention keeps the newest few archives and deletes the rest. Any `backup_*.zip` in
 * the share used to count, so another app's files filled the window and were deleted, and an
 * undatable name (sorted as Instant.MAX) held a slot forever. Only this app's dated archives
 * count now, and only they are ever deleted.
 */
class RemoteRetentionTest {

    private data class Item(val name: String, val at: Instant)

    private fun dated(day: Int) = Item(
        "backup_202611${"%02d".format(day)}_100000_x.zip",
        Instant.parse("2026-11-${"%02d".format(day)}T10:00:00Z"),
    )

    @Test
    fun `undatable and foreign names neither count nor go`() {
        val foreign = Item("backup_notes.zip", Instant.parse("2026-01-01T00:00:00Z"))
        val undatable = Item("backup_x.zip", Instant.MAX)
        val items = listOf(undatable, dated(6), foreign, dated(5), dated(4), dated(3), dated(2), dated(1))

        val gone = remoteBackupsToDelete(items, name = { it.name }, at = { it.at }, keep = 5)

        assertEquals(listOf(dated(1)), gone)
    }

    @Test
    fun `foreign names do not use up the window`() {
        val items = listOf(
            Item("backup_notes.zip", Instant.parse("2026-12-01T00:00:00Z")),
            Item("backup_x.zip", Instant.MAX),
        ) + (1..5).map { dated(it) }

        assertEquals(emptyList<Item>(), remoteBackupsToDelete(items, name = { it.name }, at = { it.at }, keep = 5))
    }
}

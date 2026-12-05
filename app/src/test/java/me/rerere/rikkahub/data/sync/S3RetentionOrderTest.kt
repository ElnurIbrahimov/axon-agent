package me.rerere.rikkahub.data.sync

import java.time.Instant
import me.rerere.rikkahub.data.sync.s3.S3Object
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Retention keeps the newest archives of the newest-first list and deletes the rest. S3 listings
 * from some compatible servers carry no LastModified, and a missing time counted as 1970: the
 * backup just uploaded sorted last and was the first to be deleted. WebDAV had the same bug and
 * reads the time from the file name instead; S3 now does too.
 */
class S3RetentionOrderTest {

    private fun obj(name: String, lastModified: Instant?) =
        S3Object(key = "rikkahub_backups/$name", size = 1, etag = null, lastModified = lastModified, storageClass = null)

    @Test
    fun `an archive without a server time is ordered by the time in its name`() {
        val items = s3BackupItems(
            listOf(
                obj("backup_20261001_100000_a.zip", Instant.parse("2026-10-01T10:00:00Z")),
                obj("backup_20261030_120000_c.zip", null),
                obj("backup_20261015_100000_b.zip", Instant.parse("2026-10-15T10:00:00Z")),
            ),
        )
        assertEquals(
            listOf("backup_20261030_120000_c.zip", "backup_20261015_100000_b.zip", "backup_20261001_100000_a.zip"),
            items.map { it.displayName },
        )
    }
}

package me.rerere.rikkahub.data.sync

import android.app.Application
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDateTime
import java.util.zip.ZipFile

/**
 * Before Room upgrades an older database, a restorable copy of it is kept - once per old
 * version, the newest two, never touching the other snapshot kinds.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PreUpgradeSnapshotTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private fun database(version: Int, bytes: Int = 4096): File {
        val header = ByteArray(bytes)
        "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII).copyInto(header)
        header[60] = (version ushr 24).toByte()
        header[61] = (version ushr 16).toByte()
        header[62] = (version ushr 8).toByte()
        header[63] = version.toByte()
        return temporary.newFile("rikka_hub").apply { writeBytes(header) }
    }

    private val now = LocalDateTime.of(2026, 11, 13, 20, 0, 0)

    @Test
    fun `an older database is copied as a restorable backup`() {
        val db = database(version = 57)
        File(db.path + "-wal").writeBytes(ByteArray(100) { 7 })
        val dir = temporary.newFolder("auto")

        val copy = PreUpgradeSnapshot.keepIfUpgrading(db, dir, currentVersion = 58, now = now)!!

        assertEquals("pre_upgrade_20261113_200000_v57.zip", copy.name)
        ZipFile(copy).use { zip ->
            assertEquals(
                setOf(DatabaseBackup.ARCHIVE_DATABASE, DatabaseBackup.WAL, BACKUP_MANIFEST_ENTRY),
                zip.entries().asSequence().map { it.name }.toSet(),
            )
            val manifest = Json { ignoreUnknownKeys = true }.decodeFromString(
                BackupManifest.serializer(),
                zip.getInputStream(zip.getEntry(BACKUP_MANIFEST_ENTRY)).readBytes().decodeToString(),
            )
            assertTrue(manifest.includesDatabase)
        }
        assertTrue(AutoSnapshotRunner.listSnapshots(dir).any { it.name == copy.name })
        assertTrue("no temp file left", dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    @Test
    fun `nothing is copied for a current, newer, missing or foreign database`() {
        val dir = temporary.newFolder("auto")
        assertNull(PreUpgradeSnapshot.keepIfUpgrading(database(version = 58), dir, 58, now))
        assertNull(PreUpgradeSnapshot.keepIfUpgrading(File(temporary.root, "absent"), dir, 58, now))
        val foreign = temporary.newFile("foreign").apply { writeBytes(ByteArray(200)) }
        assertNull(PreUpgradeSnapshot.keepIfUpgrading(foreign, dir, 58, now))
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `one copy per old version, the newest two kept, other snapshots untouched`() {
        val dir = temporary.newFolder("auto")
        File(dir, "auto_20261101_030000.zip").writeText("auto")
        File(dir, "pre_restore_20261101_030000.zip").writeText("restore")
        File(dir, "pre_upgrade_20261001_100000_v55.zip").writeText("old")
        File(dir, "pre_upgrade_20261020_100000_v56.zip").writeText("old")
        val db = database(version = 57)

        assertNotNull(PreUpgradeSnapshot.keepIfUpgrading(db, dir, 58, now))
        assertNull("v57 already copied", PreUpgradeSnapshot.keepIfUpgrading(db, dir, 58, now.plusHours(1)))

        val names = dir.listFiles().orEmpty().map { it.name }.toSet()
        assertEquals(
            setOf(
                "auto_20261101_030000.zip",
                "pre_restore_20261101_030000.zip",
                "pre_upgrade_20261020_100000_v56.zip",
                "pre_upgrade_20261113_200000_v57.zip",
            ),
            names,
        )
    }

    @Test
    fun `no copy when the disk is too full`() {
        val dir = temporary.newFolder("auto")
        assertNull(PreUpgradeSnapshot.keepIfUpgrading(database(version = 57), dir, 58, now, freeBytes = { 10L }))
    }
}

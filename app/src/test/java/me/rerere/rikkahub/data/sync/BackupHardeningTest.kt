package me.rerere.rikkahub.data.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * deep-10 06-F2/F3/F7/F9 - pins the backup hardening: caps are enforced on the bytes
 * actually decompressed (declared zip sizes cannot be trusted), a corrupt restore journal
 * stops startup without destroying the recovery payload (the launch catch is widened so it
 * reports instead of crash-looping), failed-* payloads are pruned to the newest few, and
 * single-use temp archives are swept.
 */
class BackupHardeningTest {

    private fun tempRoot(): File =
        java.nio.file.Files.createTempDirectory("backup-hardening").toFile()

    @Test
    fun `copy limit counts actual bytes and aborts past the cap`() {
        val bytes = ByteArray(300_000) { 7 }
        val out = ByteArrayOutputStream()
        val copied = ByteArrayInputStream(bytes).copyToWithLimit(out, 400_000) { "too big" }
        assertEquals(300_000L, copied)
        assertEquals(300_000, out.size())

        try {
            ByteArrayInputStream(bytes).copyToWithLimit(ByteArrayOutputStream(), 100_000) { "too big" }
            fail("expected the limit to abort the copy")
        } catch (e: IllegalArgumentException) {
            assertEquals("too big", e.message)
        }
    }

    @Test
    fun `bounded zip entry read refuses oversized decompressed content`() {
        val root = tempRoot()
        try {
            val zipFile = File(root, "archive.zip")
            ZipOutputStream(zipFile.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("big.bin"))
                zip.write(ByteArray(512_000) { 1 })
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("small.txt"))
                zip.write("hello".toByteArray())
                zip.closeEntry()
            }
            ZipFile(zipFile).use { zip ->
                val big = zip.getEntry("big.bin")
                val small = zip.getEntry("small.txt")
                // The cap is enforced while reading the stream; a lying declared size cannot
                // get the payload into memory.
                assertNull(readZipEntryBounded(zip, big, 100_000))
                assertEquals("hello", readZipEntryBounded(zip, small, 100_000)!!.decodeToString())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `corrupt restore journal stops startup and quarantines the payload without destroying it`() = runBlocking {
        val root = tempRoot()
        try {
            val pending = File(root, "pending")
            File(pending, "journal.json").apply { parentFile!!.mkdirs() }.writeText("{not json")
            File(pending, "originals/database/rikka_hub").apply { parentFile!!.mkdirs() }
                .writeText("old database")
            File(pending, "payload/files").mkdirs()

            val restore = PendingRestore(
                root = root,
                databaseFile = File(root, "databases/app.db"),
                filesDir = File(root, "files"),
            )

            try {
                restore.apply { }
                fail("startup must stop when the journal cannot be read")
            } catch (e: Exception) {
                // Any failure type is fine here: the point is that the launch catch is
                // widened (pinned below) so this surfaces as a report, not a crash loop.
                assertNotNull(e)
            }
            // Ten-lens 07-P2 - supersedes the deep-10 "pending must stay" pin. An
            // unreadable journal re-throws on EVERY launch AND createStagingDirectory()
            // refuses while pending exists, so leaving it in place wedged the restore
            // feature forever. Android blocks APK downgrades, so the theoretical
            // "decodes again after a downgrade" retry path cannot exist; the payload is
            // renamed to failed-* (same bytes, kept for adb recovery) and new restores
            // are unblocked.
            assertFalse("pending must not stay wedged", pending.exists())
            val quarantined = root.listFiles()!!.single { it.name.startsWith("failed-") }
            assertEquals(
                "old database",
                File(quarantined, "originals/database/rikka_hub").readText().replace("\r\n", "\n"),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `failed payloads are pruned to the newest few`() = runBlocking {
        val root = tempRoot()
        try {
            // Four quarantined payloads with staggered mtimes.
            for (i in 1..4) {
                val dir = File(root, "failed-payload-$i").apply { mkdirs() }
                File(dir, "marker").writeText("x")
                dir.setLastModified(1_000_000_000_000L + i * 60_000L)
            }
            val restore = PendingRestore(
                root = root,
                databaseFile = File(root, "databases/app.db"),
                filesDir = File(root, "files"),
            )
            val applied = restore.apply { }
            assertFalse("no pending payload to apply", applied)

            val remaining = root.listFiles()!!.filter { it.name.startsWith("failed-") }
            assertEquals(2, remaining.size)
            assertTrue(remaining.any { it.name == "failed-payload-4" })
            assertTrue(remaining.any { it.name == "failed-payload-3" })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `stale temp archives are swept and keepers survive`() {
        val root = tempRoot()
        try {
            File(root, "temp_restore_1.zip").writeText("x")
            File(root, "temp_browse_2.zip").writeText("x")
            File(root, "temp_chatbox_3.zip").writeText("x")
            File(root, "backup-browse-a").mkdirs()
            // deep-20 C16 - the passphrase-restore decrypt target must be swept too.
            File(root, "decrypted_1750000000000.zip").writeText("x")
            File(root, "keep.bin").writeText("x")

            val removed = pruneStaleTempArchives(root)
            assertEquals(5, removed)
            assertTrue(File(root, "keep.bin").exists())
            assertFalse(
                root.listFiles()!!.any {
                    it.name.startsWith("temp_") || it.name.startsWith("backup-browse-") ||
                        it.name.startsWith("decrypted_")
                },
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `plaintext leftovers are swept and a running backup's scratch survives`() {
        val root = tempRoot()
        try {
            val now = 1_800_000_000_000L
            val old = now - STALE_SCRATCH_MS - 60_000L
            File(root, "safe-verify-1.zip").apply { writeText("x") }.setLastModified(old)
            File(root, "backup-123").apply { mkdirs() }.also { File(it, "rikka_hub").writeText("db") }
                .setLastModified(old)
            File(root, "backup-456").apply { mkdirs() }.also { File(it, "rikka_hub").writeText("db") }
                .setLastModified(now - 60_000L)
            File(root, "safe-verify-2.zip").apply { writeText("x") }.setLastModified(now - 60_000L)
            File(root, "x.zip.dec.tmp").apply { writeText("x") }.setLastModified(now)
            File(root, "y.zip.enc.tmp").apply { writeText("x") }.setLastModified(now)

            val removed = pruneStaleTempArchives(root, nowMs = now)

            assertFalse(File(root, "safe-verify-1.zip").exists())
            assertFalse(File(root, "backup-123").exists())
            assertFalse(File(root, "x.zip.dec.tmp").exists())
            assertFalse(File(root, "y.zip.enc.tmp").exists())
            assertTrue("a running backup may own fresh scratch", File(root, "backup-456/rikka_hub").exists())
            assertTrue(File(root, "safe-verify-2.zip").exists())
            assertEquals(4, removed)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `backup readers enforce caps on the decompressed stream`() {
        val manager = File("src/main/java/me/rerere/rikkahub/data/sync/BackupManager.kt").readText().replace("\r\n", "\n")
        assertTrue(manager.contains("input.copyToWithLimit("))
        assertFalse(
            "staging must not trust declared sizes for accounting",
            manager.contains("totalBytes += entry.size.coerceAtLeast(0)"),
        )
        val browser = File("src/main/java/me/rerere/rikkahub/data/sync/BackupBrowser.kt").readText().replace("\r\n", "\n")
        assertTrue(browser.contains("readZipEntryBounded(zip, entry, BACKUP_MAX_JSON_BYTES)"))
        assertTrue(browser.contains("input.copyToWithLimit("))

        val app = File("src/main/java/me/rerere/rikkahub/AxonApp.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "a bad staged restore must degrade to a report, never crash the launch (06-F3)",
            app.contains("Backup restore failed unexpectedly"),
        )
        assertTrue(app.contains("pruneStaleTempArchives(cacheDir)"))
    }
}

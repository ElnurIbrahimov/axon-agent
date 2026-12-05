package me.rerere.rikkahub.data.sync

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class PendingRestoreTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun restore() = PendingRestore(
        File(temporary.root, "restore"), database(), File(temporary.root, "files")
    )

    private fun database() = File(temporary.root, "databases/rikka_hub")

    private fun write(file: File, contents: String): File {
        file.parentFile!!.mkdirs()
        file.writeText(contents)
        return file
    }

    private fun stage(restore: PendingRestore): File = restore.createStagingDirectory().also {
        write(File(it, "payload/database/rikka_hub"), "new database")
        write(File(it, "payload/files/upload/photo"), "new photo")
        write(File(it, "settings.json"), "new settings")
        restore.publish(it)
    }

    @Test fun publishingDoesNotTouchLiveFiles() {
        write(database(), "old database")
        write(File(database().path + "-wal"), "old wal")
        stage(restore())
        assertEquals("old database", database().readText(Charsets.UTF_8).replace("\r\n", "\n"))
        assertEquals("old wal", File(database().path + "-wal").readText(Charsets.UTF_8).replace("\r\n", "\n"))
        assertFalse(File(temporary.root, "files/upload/photo").exists())
    }

    @Test fun installsStandaloneDatabaseAndDoesNotReplayOnLaterLaunches() = runBlocking {
        write(database(), "old database")
        listOf("-wal", "-shm", "-journal").forEach { write(File(database().path + it), "old") }
        stage(restore())
        val restored = restore().apply {
            assertEquals("new settings", it)
            assertEquals("new database", database().readText(Charsets.UTF_8).replace("\r\n", "\n"))
            assertEquals("new photo", File(temporary.root, "files/upload/photo").readText(Charsets.UTF_8).replace("\r\n", "\n"))
            listOf("-wal", "-shm", "-journal").forEach { suffix ->
                assertFalse(File(database().path + suffix).exists())
            }
        }
        assertTrue(restored)
        database().writeText("subsequent user changes")
        assertFalse(restore().apply { error("Settings must not be applied again") })
        assertEquals("subsequent user changes", database().readText(Charsets.UTF_8).replace("\r\n", "\n"))
    }

    @Test fun failedSettingsWriteRestoresOriginalDatabaseAndSidecarsAndCanRetry() = runBlocking {
        write(database(), "old database")
        write(File(database().path + "-wal"), "old wal")
        write(File(temporary.root, "files/upload/photo"), "old photo")
        stage(restore())
        try {
            restore().apply { throw IOException("Disk full") }
            error("Expected failure")
        } catch (_: RestoreFailedException) {
            assertEquals("old database", database().readText(Charsets.UTF_8).replace("\r\n", "\n"))
            assertEquals("old wal", File(database().path + "-wal").readText(Charsets.UTF_8).replace("\r\n", "\n"))
            assertEquals("old photo", File(temporary.root, "files/upload/photo").readText(Charsets.UTF_8).replace("\r\n", "\n"))
        }
        stage(restore())
        restore().apply { }
        assertEquals("new database", database().readText(Charsets.UTF_8).replace("\r\n", "\n"))
        assertFalse(File(database().path + "-wal").exists())
    }

    @Test fun failedInitialJournalWriteKeepsOriginalDataAndDoesNotBlockLaterLaunches() = runBlocking {
        write(database(), "old database")
        write(File(database().path + "-wal"), "old wal")
        write(File(temporary.root, "files/upload/photo"), "old photo")
        stage(restore())
        // Force a real I/O failure without relying on disk capacity or filesystem permissions.
        assertTrue(File(temporary.root, "restore/pending/journal.json.tmp").mkdir())

        try {
            restore().apply { error("Settings must not be applied without a journal") }
            error("Expected failure")
        } catch (e: RestoreFailedException) {
            assertTrue(e.cause is IOException)
        }

        assertEquals("old database", database().readText(Charsets.UTF_8).replace("\r\n", "\n"))
        assertEquals("old wal", File(database().path + "-wal").readText(Charsets.UTF_8).replace("\r\n", "\n"))
        assertEquals("old photo", File(temporary.root, "files/upload/photo").readText(Charsets.UTF_8).replace("\r\n", "\n"))
        assertFalse(File(temporary.root, "restore/pending").exists())
        val failed = File(temporary.root, "restore").listFiles()!!.single { it.name.startsWith("failed-") }
        // Ten-lens 2026-10-11 L6-05 - the quarantine scrubs the staged database copy (it
        // can carry plaintext credentials from older archives); the payload dir itself
        // stays for diagnosis. (No journal here: this test's premise is that its write
        // never completed.)
        assertFalse(File(failed, "payload/database/rikka_hub").exists())
        assertFalse(restore().apply { error("Failed restore must not be replayed") })

        stage(restore())
        assertTrue(restore().apply { })
        assertEquals("new database", database().readText(Charsets.UTF_8).replace("\r\n", "\n"))
    }

    @Test fun unreadableJournalIsQuarantinedAndDoesNotWedgeLaterRestores() = runBlocking {
        write(database(), "old database")
        stage(restore())
        try {
            restore().apply { throw SimulatedProcessDeath() }
        } catch (_: SimulatedProcessDeath) {
            // The live database has been replaced, but the original is still needed for recovery.
        }
        val pending = File(temporary.root, "restore/pending")
        File(pending, "journal.json").writeText("invalid journal")

        try {
            restore().apply { error("Settings must not be applied with an invalid journal") }
            error("Expected failure")
        } catch (_: SerializationException) {
            // Startup must stop because the live files may already have been replaced.
        }

        // Ten-lens 07-P2 - the unreadable pending dir is renamed to failed-* (payload +
        // originals kept for adb recovery) instead of re-throwing on every launch
        // forever, which also pinned createStagingDirectory shut.
        assertFalse("pending must not stay wedged", pending.exists())
        val quarantined = File(temporary.root, "restore").listFiles()!!
            .single { it.name.startsWith("failed-") }
        assertEquals("old database", File(quarantined, "originals/database/rikka_hub").readText(Charsets.UTF_8).replace("\r\n", "\n"))
        assertEquals("new database", database().readText(Charsets.UTF_8).replace("\r\n", "\n"))

        // And the next restore is no longer blocked.
        stage(restore())
        assertTrue(restore().apply { })
        assertEquals("new database", database().readText(Charsets.UTF_8).replace("\r\n", "\n"))
    }

    @Test fun corruptJournalOnFreshStageIsQuarantinedAndUnblocksStaging() = runBlocking {
        // Ten-lens 07-P2 - the wedge reproduces without any interruption: stage a payload,
        // corrupt its journal, and every later launch used to re-throw while
        // createStagingDirectory() refused forever.
        stage(restore())
        val pending = File(temporary.root, "restore/pending")
        File(pending, "journal.json").writeText("not a journal")
        try {
            restore().apply { error("no settings apply with an unreadable journal") }
            error("Expected failure")
        } catch (_: SerializationException) {
        }
        assertFalse(pending.exists())
        assertTrue(restore().createStagingDirectory().isDirectory)
    }

    @Test fun restartResumesInstallationInterruptedBeforeCommit() = runBlocking {
        write(database(), "old database")
        write(File(database().path + "-wal"), "old wal")
        stage(restore())
        try {
            // Error bypasses ordinary exception rollback, simulating process loss after file moves.
            restore().apply { throw SimulatedProcessDeath() }
        } catch (_: SimulatedProcessDeath) {
            assertTrue(File(temporary.root, "restore/pending").exists())
        }
        restore().apply { assertEquals("new settings", it) }
        assertEquals("new database", database().readText(Charsets.UTF_8).replace("\r\n", "\n"))
        assertFalse(File(database().path + "-wal").exists())
        assertFalse(File(temporary.root, "restore/pending").exists())
    }

    @Test fun filesOnlyRestoreLeavesDatabaseAndWalUntouched() = runBlocking {
        write(database(), "old database")
        write(File(database().path + "-wal"), "old wal")
        val restore = restore()
        val staging = restore.createStagingDirectory()
        write(File(staging, "payload/files/fonts/custom.ttf"), "font")
        restore.publish(staging)
        restore.apply { error("No settings in backup") }
        assertEquals("old database", database().readText(Charsets.UTF_8).replace("\r\n", "\n"))
        assertEquals("old wal", File(database().path + "-wal").readText(Charsets.UTF_8).replace("\r\n", "\n"))
        assertEquals("font", File(temporary.root, "files/fonts/custom.ttf").readText(Charsets.UTF_8).replace("\r\n", "\n"))
    }

    @Test fun `what a restore replaced stays for a week`() = runBlocking {
        write(database(), "old database")
        write(File(temporary.root, "files/upload/photo"), "old photo")
        stage(restore())
        val restoredAt = 1_800_000_000_000L
        assertTrue(restore().apply(nowMs = restoredAt) { })

        val replaced = File(temporary.root, "restore/replaced-$restoredAt/originals")
        assertEquals("old database", File(replaced, "database/rikka_hub").readText(Charsets.UTF_8).replace("\r\n", "\n"))
        assertEquals("old photo", File(replaced, "files/upload/photo").readText(Charsets.UTF_8).replace("\r\n", "\n"))
        assertEquals("new database", database().readText(Charsets.UTF_8).replace("\r\n", "\n"))
        assertFalse(File(temporary.root, "restore").listFiles()!!.any { it.name.startsWith("completed-") })

        // Six days later the next launch still keeps it.
        assertFalse(restore().apply(nowMs = restoredAt + 6 * DAY_MS) { error("nothing pending") })
        assertTrue(File(replaced, "database/rikka_hub").isFile)
    }

    @Test fun `a week later it is gone`() = runBlocking {
        write(database(), "old database")
        stage(restore())
        val restoredAt = 1_800_000_000_000L
        assertTrue(restore().apply(nowMs = restoredAt) { })
        assertTrue(File(temporary.root, "restore/replaced-$restoredAt").isDirectory)

        assertFalse(restore().apply(nowMs = restoredAt + 7 * DAY_MS + 60_000L) { error("nothing pending") })

        assertFalse(File(temporary.root, "restore").listFiles()!!.any { it.name.startsWith("replaced-") })
        assertEquals("new database", database().readText(Charsets.UTF_8).replace("\r\n", "\n"))
    }

    @Test fun cannotReplaceAlreadyPendingRestore() {
        stage(restore())
        assertThrows(IllegalStateException::class.java) { restore().createStagingDirectory() }
    }

    @Test fun rejectsArchiveTraversalPaths() {
        for (path in listOf("../database", "/absolute", "skills/../../database", "skills/..\\database")) {
            assertThrows(IllegalArgumentException::class.java) {
                PendingRestore.resolveInside(temporary.root, path)
            }
        }
    }

    private class SimulatedProcessDeath : Error()

    private companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
    }
}

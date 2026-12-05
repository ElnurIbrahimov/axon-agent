package me.rerere.rikkahub.data.sync

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.1.8 - a backup from a newer app build must be rejected with an
 * explanation before Room opens it; never surface Room's raw downgrade error.
 */
class NewerBackupSchemaTest {

    private val directory: File = Files.createTempDirectory("newer-backup-schema-test-").toFile()

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    private fun sqliteFile(name: String, version: Int?, magic: Boolean = true): File {
        val file = File(directory, name)
        val header = ByteArray(100)
        if (magic) "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII).copyInto(header)
        if (version != null) {
            header[60] = ((version ushr 24) and 0xFF).toByte()
            header[61] = ((version ushr 16) and 0xFF).toByte()
            header[62] = ((version ushr 8) and 0xFF).toByte()
            header[63] = (version and 0xFF).toByte()
        }
        file.writeBytes(header)
        return file
    }

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `user version is read from a real sqlite header`() {
        assertEquals(54, DatabaseBackup.readSqliteUserVersion(sqliteFile("v54.db", 54)))
        assertEquals(53, DatabaseBackup.readSqliteUserVersion(sqliteFile("v53.db", 53)))
        assertEquals(0, DatabaseBackup.readSqliteUserVersion(sqliteFile("v0.db", 0)))
        assertEquals(1_000_000, DatabaseBackup.readSqliteUserVersion(sqliteFile("big.db", 1_000_000)))
    }

    @Test
    fun `non-sqlite and truncated files are not misread as newer`() {
        val notSqlite = File(directory, "garbage.db").apply { writeBytes(ByteArray(200) { it.toByte() }) }
        assertNull(DatabaseBackup.readSqliteUserVersion(notSqlite))
        val truncated = File(directory, "short.db").apply { writeBytes(ByteArray(10)) }
        assertNull(DatabaseBackup.readSqliteUserVersion(truncated))
        assertNull(DatabaseBackup.readSqliteUserVersion(File(directory, "missing.db")))
    }

    @Test
    fun `the exception explains the update path instead of printing a Room downgrade`() {
        val error = NewerBackupSchemaException(backupSchemaVersion = 60, backupAppVersion = "2.9.00")
        val message = error.message.orEmpty()
        assertTrue("names the newer schema", message.contains("v60"))
        assertTrue("names the app version from the manifest", message.contains("2.9.00"))
        assertTrue("names the supported version", message.contains("v${me.rerere.rikkahub.data.db.DATABASE_SCHEMA_VERSION}"))
        assertTrue("tells the user what to do", message.contains("Update Axon Agent"))
        assertTrue(
            "no raw Room downgrade wording leaks",
            !message.contains("Room", ignoreCase = true) &&
                !message.contains("Migration", ignoreCase = true),
        )
        // The app version is optional (older archives have no manifest).
        assertNotNull(NewerBackupSchemaException(60, null).message)
    }

    @Test
    fun `stage restore judges the schema before Room opens the staged copy`() {
        val manager = repoFile("app/src/main/java/me/rerere/rikkahub/data/sync/BackupManager.kt").readText().replace("\r\n", "\n")
        val restoreBody = manager.substringAfter("suspend fun stageRestore").substringBefore("private suspend fun buildManifest")
        val versionCheck = restoreBody.indexOf("readSqliteUserVersion")
        val roomOpen = restoreBody.indexOf("AppDatabaseFactory.create")
        assertTrue("the version probe exists", versionCheck >= 0)
        assertTrue("the staged copy is judged before Room opens it", roomOpen > versionCheck)
        assertTrue(
            "the distinct exception carries the manifest app version",
            restoreBody.contains("NewerBackupSchemaException(backupSchemaVersion, archiveManifest?.appVersion)"),
        )
        assertTrue(
            "only a NEWER schema is rejected here (older ones still migrate)",
            restoreBody.contains("backupSchemaVersion > me.rerere.rikkahub.data.db.DATABASE_SCHEMA_VERSION"),
        )
    }

    @Test
    fun `folder deletion is one transaction`() {
        // Audit 2026-10-18 P1.1.7 - unfiling and deleting used to be two independent writes.
        val repository = repoFile("app/src/main/java/me/rerere/rikkahub/data/repository/FolderRepository.kt").readText().replace("\r\n", "\n")
        val deleteBody = repository.substringAfter("suspend fun deleteFolder").substringBefore("private fun FolderEntity")
        assertTrue(deleteBody.contains("database.withTransaction"))
        val transactionBody = deleteBody.substringAfter("database.withTransaction")
        val clearIndex = transactionBody.indexOf("conversationDAO.clearFolder")
        val deleteIndex = transactionBody.indexOf("folderDAO.deleteById")
        assertTrue("both writes exist", clearIndex >= 0 && deleteIndex >= 0)
        assertTrue("both writes are inside the transaction", clearIndex > 0 && deleteIndex > clearIndex)
    }
}

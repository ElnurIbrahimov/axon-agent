package me.rerere.rikkahub.data.sync

import android.app.Application
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The daily safe backup leaves the phone as the same encrypted file: to the servers first, then
 * to his own Telegram chat, a smaller copy when it is over Telegram's limit, nothing that is not
 * encrypted, and one place failing never stops the others. Server copies rotate only after the
 * new one is listed at full size, and a shrunk run deletes nothing there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SafeBackupOffPhoneTest {
    @get:Rule val temporary = TemporaryFolder()

    private val passphrase = "Leonie's long passphrase".toCharArray()

    /** A small zip, as createBackup writes one; random bytes, so its size barely changes when zipped. */
    private fun plainArchive(name: String, bytes: Int): java.io.File {
        val archive = temporary.newFile(name)
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(DatabaseBackup.ARCHIVE_DATABASE))
            zip.write(ByteArray(bytes).also { java.util.Random(bytes.toLong()).nextBytes(it) })
            zip.closeEntry()
        }
        return archive
    }

    /** The same zip locked by the backup cipher, as the daily run leaves it. */
    private fun sealedArchive(name: String, bytes: Int) = plainArchive(name, bytes).also { BackupCipher.encrypt(it, passphrase) }

    /** Records every send in order: place, the file's path and whether it was the smaller copy. */
    private class Recorder {
        val calls = mutableListOf<Triple<String, String, Boolean>>()
        fun places(failWebDav: Boolean = false) = OffPhonePlaces(
            webDav = { file ->
                if (failWebDav) throw IOException("Failed to put file: 507 Insufficient Storage")
                calls += Triple("webdav", file.path, false)
            },
            s3 = { file -> calls += Triple("s3", file.path, false) },
            telegram = { file, core -> calls += Triple("telegram", file.path, core) },
        )
    }

    @Test
    fun `a file the cipher does not recognise never leaves the phone`() = runBlocking {
        val plain = plainArchive("backup_plain.zip", 2048)
        val recorder = Recorder()

        val outcome = sendSafeBackupOffPhone(plain, recorder.places(), mayLeave = true, telegramLimitBytes = Long.MAX_VALUE) {
            error("no smaller copy is made for a file that is not sent")
        }

        assertEquals(listOf<OffPhoneProblem>(OffPhoneProblem.NotEncrypted), outcome.problems)
        assertTrue(outcome.sent.isEmpty())
        assertTrue("nothing was sent anywhere", recorder.calls.isEmpty())
    }

    @Test
    fun `the same file goes to the servers first, then to his Telegram chat`() = runBlocking {
        val sealed = sealedArchive("backup_sealed.zip", 4096)
        val recorder = Recorder()

        val outcome = sendSafeBackupOffPhone(sealed, recorder.places(), mayLeave = true, telegramLimitBytes = sealed.length()) {
            error("under the limit no smaller copy is made")
        }

        assertEquals(listOf(OffPhonePlace.WEBDAV, OffPhonePlace.S3, OffPhonePlace.TELEGRAM), outcome.sent)
        assertTrue(outcome.problems.isEmpty())
        assertEquals(
            listOf(Triple("webdav", sealed.path, false), Triple("s3", sealed.path, false), Triple("telegram", sealed.path, false)),
            recorder.calls,
        )
    }

    @Test
    fun `over Telegram's limit his chat gets the smaller copy and the servers the full one`() = runBlocking {
        val sealed = sealedArchive("backup_full.zip", 64 * 1024)
        val core = sealedArchive("backup_core.zip", 1024)
        val recorder = Recorder()

        val outcome = sendSafeBackupOffPhone(sealed, recorder.places(), mayLeave = true, telegramLimitBytes = sealed.length() - 1) { core }

        assertEquals(listOf(OffPhonePlace.WEBDAV, OffPhonePlace.S3, OffPhonePlace.TELEGRAM_CORE), outcome.sent)
        assertEquals(
            listOf(Triple("webdav", sealed.path, false), Triple("s3", sealed.path, false), Triple("telegram", core.path, true)),
            recorder.calls,
        )
        assertFalse("the smaller copy is deleted once sent", core.exists())
        assertTrue("the full copy is the caller's to delete", sealed.exists())
    }

    @Test
    fun `a smaller copy still over the limit is recorded and not sent`() = runBlocking {
        val sealed = sealedArchive("backup_big.zip", 64 * 1024)
        val core = sealedArchive("backup_core_big.zip", 32 * 1024)
        val coreBytes = core.length()
        val recorder = Recorder()

        val outcome = sendSafeBackupOffPhone(sealed, recorder.places(), mayLeave = true, telegramLimitBytes = 1024) { core }

        assertEquals(listOf(OffPhonePlace.WEBDAV, OffPhonePlace.S3), outcome.sent)
        assertEquals(listOf<OffPhoneProblem>(OffPhoneProblem.TooBigForTelegram(coreBytes)), outcome.problems)
        assertTrue("Telegram got nothing", recorder.calls.none { it.first == "telegram" })
        assertFalse(core.exists())
    }

    @Test
    fun `a smaller copy the cipher does not recognise is not sent either`() = runBlocking {
        val sealed = sealedArchive("backup_big2.zip", 64 * 1024)
        val plainCore = plainArchive("backup_core_plain.zip", 512)
        val recorder = Recorder()

        val outcome = sendSafeBackupOffPhone(sealed, recorder.places(), mayLeave = true, telegramLimitBytes = 2048) { plainCore }

        assertTrue(OffPhoneProblem.NotEncrypted in outcome.problems)
        assertTrue(recorder.calls.none { it.first == "telegram" })
        assertFalse(plainCore.exists())
    }

    @Test
    fun `one place failing spares the others`() = runBlocking {
        val sealed = sealedArchive("backup_partial.zip", 4096)
        val recorder = Recorder()

        val outcome = sendSafeBackupOffPhone(sealed, recorder.places(failWebDav = true), mayLeave = true, telegramLimitBytes = Long.MAX_VALUE) {
            error("not needed")
        }

        assertEquals(listOf(OffPhonePlace.S3, OffPhonePlace.TELEGRAM), outcome.sent)
        val failed = outcome.problems.single() as OffPhoneProblem.Failed
        assertEquals(OffPhonePlace.WEBDAV, failed.place)
        assertTrue(failed.message, failed.message.contains("507"))
    }

    @Test
    fun `the nightly copy waits for Wi-Fi, and with nowhere to send it says so`() = runBlocking {
        val sealed = sealedArchive("backup_wait.zip", 2048)
        val recorder = Recorder()

        val waiting = sendSafeBackupOffPhone(sealed, recorder.places(), mayLeave = false, telegramLimitBytes = Long.MAX_VALUE) { error("no") }
        assertEquals(listOf<OffPhoneProblem>(OffPhoneProblem.WaitingForWifi), waiting.problems)
        assertTrue(recorder.calls.isEmpty())

        val nowhere = sendSafeBackupOffPhone(sealed, OffPhonePlaces(), mayLeave = true, telegramLimitBytes = Long.MAX_VALUE) { error("no") }
        assertEquals(listOf<OffPhoneProblem>(OffPhoneProblem.Nowhere), nowhere.problems)
    }

    @Test
    fun `only his own chat with a working bot ever gets a backup`() {
        val sam = 4_101L
        val dana = 4_102L
        val bot = TelegramBotConfig(token = "123:abc", enabled = true)
        assertEquals("the default chat", sam, safeBackupTelegramChat(bot.copy(defaultChatId = sam, whitelist = setOf(sam, dana))))
        assertNull("the one whitelisted person may be a friend: no default chat, no backup", safeBackupTelegramChat(bot.copy(whitelist = setOf(dana))))
        assertNull("two people and no default chat: not his alone", safeBackupTelegramChat(bot.copy(whitelist = setOf(sam, dana))))
        assertNull("a group as the default chat", safeBackupTelegramChat(bot.copy(defaultChatId = -1_001_234L, whitelist = setOf(sam, dana))))
        assertNull("the bot switched off", safeBackupTelegramChat(bot.copy(enabled = false, defaultChatId = sam)))
        assertNull("no token", safeBackupTelegramChat(bot.copy(token = "", defaultChatId = sam)))
    }

    /** A server folder in memory: what it stores is what it lists. */
    private class ServerFolder(val files: MutableMap<String, Long> = mutableMapOf()) : RemoteSafeBackupFolder {
        var truncate = false
        override suspend fun sizes(): Map<String, Long> = files.toMap()
        override suspend fun upload(name: String, file: java.io.File) {
            files[name] = if (truncate) file.length() / 2 else file.length()
        }
        override suspend fun delete(name: String) {
            files.remove(name)
        }
    }

    private fun oldCopies() = mutableMapOf(
        "axon_safe_20261101_030000.zip" to 10L,
        "axon_safe_20261102_030000.zip" to 10L,
        "axon_safe_20261103_030000.zip" to 10L,
        "notes.txt" to 5L,
        "backup_20261001_120000_ab12cd.zip" to 7L,
    )

    @Test
    fun `server copies rotate like the phone folder once the new one is listed at full size`() = runBlocking {
        val sealed = sealedArchive("backup_rotate.zip", 2048)
        val server = ServerFolder(oldCopies())

        copySafeBackupTo(server, sealed, "axon_safe_20261104_030000.zip", keep = 1, rotate = true)

        assertEquals(sealed.length(), server.files["axon_safe_20261104_030000.zip"])
        assertTrue("other files on the share are never touched", "notes.txt" in server.files && "backup_20261001_120000_ab12cd.zip" in server.files)
        val left = server.files.keys.filter { it.startsWith("axon_safe_") }.toSet()
        assertEquals(
            (oldCopies().keys + "axon_safe_20261104_030000.zip").filter { it.startsWith("axon_safe_") }.toSet() -
                safeBackupsToDelete(oldCopies().keys.toList() + "axon_safe_20261104_030000.zip", keep = 1).toSet(),
            left,
        )
    }

    @Test
    fun `a shrunk run deletes nothing on the server`() = runBlocking {
        val sealed = sealedArchive("backup_shrunk.zip", 2048)
        val server = ServerFolder(oldCopies())

        copySafeBackupTo(server, sealed, "axon_safe_20261104_030000.zip", keep = 1, rotate = false)

        assertEquals(oldCopies().keys + "axon_safe_20261104_030000.zip", server.files.keys)
    }

    @Test
    fun `a copy the server holds cut short is removed and nothing rotates`() {
        val sealed = sealedArchive("backup_cut.zip", 2048)
        val server = ServerFolder(oldCopies()).apply { truncate = true }

        assertThrows(IOException::class.java) {
            runBlocking { copySafeBackupTo(server, sealed, "axon_safe_20261104_030000.zip", keep = 1, rotate = true) }
        }

        assertEquals("the older copies stay, the cut one is gone", oldCopies().keys, server.files.keys)
    }

    @Test
    fun `an upload that breaks part-way leaves nothing behind and nothing rotates`() {
        val sealed = sealedArchive("backup_broken.zip", 2048)
        val server = object : RemoteSafeBackupFolder {
            val files = oldCopies()
            override suspend fun sizes(): Map<String, Long> = files.toMap()
            override suspend fun upload(name: String, file: java.io.File) {
                files[name] = file.length() / 3
                throw IOException("connection reset")
            }
            override suspend fun delete(name: String) {
                files.remove(name)
            }
        }

        assertThrows(IOException::class.java) {
            runBlocking { copySafeBackupTo(server, sealed, "axon_safe_20261104_030000.zip", keep = 1, rotate = true) }
        }

        assertEquals(oldCopies().keys, server.files.keys)
    }

    @Test
    fun `the smaller copy keeps the journal, skills and the agent's notes and leaves the bulky folders out`() {
        assertEquals(setOf(FileFolders.SKILLS, FileFolders.AGENT_HOME, FileFolders.JOURNAL), SAFE_BACKUP_CORE_FOLDERS.toSet())
        assertTrue("restore accepts every folder it carries", ARCHIVED_FILE_FOLDERS.containsAll(SAFE_BACKUP_CORE_FOLDERS))
        listOf(FileFolders.UPLOAD, FileFolders.IMAGES, FileFolders.VIDEOS, FileFolders.TOOL_OUTPUTS, FileFolders.FONTS, FileFolders.WORKSPACES)
            .forEach { assertFalse("$it stays out", it in SAFE_BACKUP_CORE_FOLDERS) }
        // Its name is never a safe backup's, so no folder's rotation counts or deletes it.
        val core = safeBackupCoreName("axon_safe_20261104_030000.zip")
        assertEquals("axon_core_20261104_030000.zip", core)
        assertNull(safeBackupStamp(core))
        assertTrue(safeBackupsToDelete(listOf(core, "axon_safe_20261104_030000.zip"), keep = 1).isEmpty())
    }
}

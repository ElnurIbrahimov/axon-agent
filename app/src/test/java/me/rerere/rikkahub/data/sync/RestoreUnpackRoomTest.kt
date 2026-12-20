package me.rerere.rikkahub.data.sync

import android.app.Application
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

/**
 * Restoring a backup, or opening one in the browser, on a nearly full phone unpacked it until the
 * disk was full: the room check only looked at what was unpacked before the entry, and the cap on
 * each entry ignored the room. Both refuse now before writing past the free room.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RestoreUnpackRoomTest {

    private val rig = ChatEngineRig()

    @After
    fun tearDown() = rig.close()

    private val mib = 1024L * 1024

    /** 300 MB free: a restore keeps 512 MB for the app, so there is no room to unpack into. */
    private val nearlyFull: (File) -> Long = { 300 * mib }

    @Test
    fun `a restore on a nearly full phone is refused before it unpacks`() {
        val manager = BackupManager(rig.app, rig.db, rig.settings, JsonInstant, rig.koin.get(), rig.koin.get(), freeSpace = nearlyFull)

        val failure = rig.drive {
            runCatching { manager.stageRestore(archive(), includeDatabase = true, includeFiles = false) }.exceptionOrNull()
        }

        assertEquals(true, failure?.message?.startsWith("Not enough free space to restore this backup"))
        assertFalse("nothing staged", File(rig.app.noBackupFilesDir, "backup-restore/pending").exists())
    }

    @Test
    fun `a backup that lies about its size stops unpacking at the free room`() {
        // 520 MB free leaves 8 MB past the 512 MB the app keeps; the entry says 1 KB and holds 16 MB.
        val manager = BackupManager(rig.app, rig.db, rig.settings, JsonInstant, rig.koin.get(), rig.koin.get(), freeSpace = { 520 * mib })

        val failure = rig.drive {
            runCatching {
                manager.stageRestore(lyingArchive(real = (16 * mib).toInt(), declared = 1024), includeDatabase = true, includeFiles = false)
            }.exceptionOrNull()
        }

        assertEquals(NOT_ENOUGH_SPACE, failure?.message)
        assertFalse("nothing staged", File(rig.app.noBackupFilesDir, "backup-restore/pending").exists())
    }

    @Test
    fun `opening a backup in the browser on a nearly full phone stops before it unpacks`() {
        val browser = BackupBrowser(rig.app, JsonInstant, rig.db, rig.repo, rig.settings, freeSpace = nearlyFull)

        val failure = rig.drive { runCatching { browser.inspect(archive()) }.exceptionOrNull() }

        assertEquals(NOT_ENOUGH_SPACE, failure?.message)
        assertEquals("no staging left in the cache", emptyList<String>(), rig.app.cacheDir.list().orEmpty().filter { it.startsWith("backup-browse-") })
    }

    @Test
    fun `opening a backup that lies about its size in the browser stops at the free room`() {
        // 8 MB past the reserve; the entry says 1 KB and holds 16 MB.
        val browser = BackupBrowser(rig.app, JsonInstant, rig.db, rig.repo, rig.settings, freeSpace = { 520 * mib })

        val failure = rig.drive {
            runCatching { browser.inspect(lyingArchive(real = (16 * mib).toInt(), declared = 1024)) }.exceptionOrNull()
        }

        assertEquals(NOT_ENOUGH_SPACE, failure?.message)
        assertEquals("no staging left in the cache", emptyList<String>(), rig.app.cacheDir.list().orEmpty().filter { it.startsWith("backup-browse-") })
    }

    @Test
    fun `a large video the browser does not unpack does not count against the room`() {
        // 1000 MB free leaves 488 MB past the reserve; the video says 600 MB, the database 64 KB.
        val browser = BackupBrowser(rig.app, JsonInstant, rig.db, rig.repo, rig.settings, freeSpace = { 1000 * mib })
        val archive = declaredArchive("upload/trip.mp4" to 600 * mib, DatabaseBackup.ARCHIVE_DATABASE to 64 * 1024L)

        val failure = rig.drive { runCatching { browser.inspect(archive) }.exceptionOrNull() }

        // The database was unpacked and judged (random bytes here, so its integrity check is where it stops).
        assertEquals("The backup database failed its integrity check.", failure?.message)
    }

    @Test
    fun `a database larger than the room is still refused before it unpacks`() {
        val browser = BackupBrowser(rig.app, JsonInstant, rig.db, rig.repo, rig.settings, freeSpace = { 1000 * mib })
        val archive = declaredArchive(DatabaseBackup.ARCHIVE_DATABASE to 600 * mib)

        val failure = rig.drive { runCatching { browser.inspect(archive) }.exceptionOrNull() }

        assertEquals(NOT_ENOUGH_SPACE, failure?.message)
        assertEquals("no staging left in the cache", emptyList<String>(), rig.app.cacheDir.list().orEmpty().filter { it.startsWith("backup-browse-") })
    }

    @Test
    fun `a large video the restore does not unpack does not count against the room`() {
        // 1000 MB free leaves 488 MB past the reserve; the video says 600 MB, the database 64 KB, and
        // files are not restored. Counting the video refused the restore up front.
        val manager = BackupManager(rig.app, rig.db, rig.settings, JsonInstant, rig.koin.get(), rig.koin.get(), freeSpace = { 1000 * mib })
        val archive = declaredArchive("upload/trip.mp4" to 600 * mib, DatabaseBackup.ARCHIVE_DATABASE to 64 * 1024L)

        val failure = rig.drive {
            runCatching { manager.stageRestore(archive, includeDatabase = true, includeFiles = false) }.exceptionOrNull()
        }

        val message = failure?.message.orEmpty()
        assertFalse(message, message.startsWith("Not enough free space"))
        assertFalse(message, message == NOT_ENOUGH_SPACE)
    }

    /** Each entry holds 64 KB of random bytes, and its central directory says it holds the size given. */
    private fun declaredArchive(vararg entries: Pair<String, Long>): File {
        val file = File.createTempFile("room-", ".zip", rig.app.cacheDir)
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            for ((name, _) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(Random(name.hashCode()).nextBytes(64 * 1024))
                zip.closeEntry()
            }
        }
        val bytes = file.readBytes()
        val buffer = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until bytes.size - 46) {
            if (buffer.getInt(i) != 0x02014b50) continue
            val nameLength = buffer.getShort(i + 28).toInt() and 0xffff
            if (i + 46 + nameLength > bytes.size) continue
            val name = String(bytes, i + 46, nameLength, Charsets.UTF_8)
            entries.firstOrNull { it.first == name }?.let { (_, declared) -> buffer.putInt(i + 24, declared.toInt()) }
        }
        file.writeBytes(bytes)
        return file
    }

    /** [real] zero bytes under the database name, whose central directory says it holds [declared]. */
    private fun lyingArchive(real: Int, declared: Int): File {
        val file = File.createTempFile("room-", ".zip", rig.app.cacheDir)
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry(DatabaseBackup.ARCHIVE_DATABASE))
            zip.write(ByteArray(real))
            zip.closeEntry()
        }
        val bytes = file.readBytes()
        val central = (bytes.size - 4 downTo 0).first { i ->
            bytes[i] == 0x50.toByte() && bytes[i + 1] == 0x4b.toByte() && bytes[i + 2] == 0x01.toByte() && bytes[i + 3] == 0x02.toByte()
        }
        java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(central + 24, declared)
        file.writeBytes(bytes)
        return file
    }

    /** An archive whose only entry is a 4 MB database (not a real one: the room check comes first). */
    private fun archive(): File {
        val file = File.createTempFile("room-", ".zip", rig.app.cacheDir)
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry(DatabaseBackup.ARCHIVE_DATABASE))
            zip.write(Random(7).nextBytes((4 * mib).toInt()))
            zip.closeEntry()
        }
        return file
    }
}

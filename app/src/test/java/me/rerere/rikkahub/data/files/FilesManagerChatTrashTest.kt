package me.rerere.rikkahub.data.files

import android.app.Application
import android.net.Uri
import androidx.room.Room
import java.io.File
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.repository.FilesRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Undo after deleting a message or a chat restored the row, but its images and documents had
 * already been unlinked, so the restored chat showed broken attachments. Deleted chat files now
 * wait in a trash for the undo window, undo moves them back, and a purge removes them for good.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FilesManagerChatTrashTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = AppScope()
    private lateinit var db: AppDatabase
    private lateinit var repo: FilesRepository
    private lateinit var files: FilesManager

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repo = FilesRepository(db.managedFileDao())
        files = FilesManager(context, repo, scope)
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
        File(context.filesDir, FileFolders.UPLOAD).deleteRecursively()
        File(context.filesDir, FileFolders.CHAT_TRASH).deleteRecursively()
    }

    private companion object {
        /** An mtime well outside Clean's fresh-file window. */
        const val LONG_AGO = 1_000_000L
    }

    private suspend fun upload(name: String, body: String): File {
        val file = File(File(context.filesDir, FileFolders.UPLOAD), name).apply {
            parentFile?.mkdirs()
            writeText(body)
        }
        repo.insert(
            ManagedFileEntity(
                folder = FileFolders.UPLOAD,
                relativePath = "${FileFolders.UPLOAD}/$name",
                displayName = name,
                mimeType = "image/png",
                sizeBytes = file.length(),
                createdAt = 1L,
                updatedAt = 1L,
            ),
        )
        return file
    }

    @Test
    fun `undo puts a deleted chat file back with its bytes`() = runBlocking {
        val photo = upload("photo.png", "the owner's picture")

        files.deleteChatFiles(listOf(Uri.fromFile(photo)))
        assertFalse("gone from the chat folder", photo.exists())

        assertEquals(1, files.restoreChatFiles(listOf(Uri.fromFile(photo))))
        assertEquals("the owner's picture", photo.readBytes().decodeToString())
        assertNotNull(repo.getByPath("${FileFolders.UPLOAD}/photo.png"))
    }

    @Test
    fun `the purge removes trashed files once the undo window has passed`() = runBlocking {
        val photo = upload("photo.png", "bytes")
        files.deleteChatFiles(listOf(Uri.fromFile(photo)))

        assertEquals("still inside the window", 0, files.purgeChatTrash(nowMs = System.currentTimeMillis()))
        assertEquals(1, files.purgeChatTrash(nowMs = System.currentTimeMillis() + FilesManager.CHAT_TRASH_RETENTION_MS + 1))

        assertEquals("nothing left to restore", 0, files.restoreChatFiles(listOf(Uri.fromFile(photo))))
        assertFalse(photo.exists())
        assertNull(repo.getByPath("${FileFolders.UPLOAD}/photo.png"))
    }

    @Test
    fun `clean keeps files in use and trashes the rest`() = runBlocking {
        val avatar = upload("avatar.png", "his face").apply { setLastModified(LONG_AGO) }
        val old = upload("old.png", "an old upload").apply { setLastModified(LONG_AGO) }
        // On disk with no file row: still cleaned.
        val loose = File(File(context.filesDir, FileFolders.UPLOAD), "loose.txt").apply { writeText("loose"); setLastModified(LONG_AGO) }
        // Written a minute ago (a tool output no saved message names yet): even "All files" leaves it.
        val fresh = upload("fresh.txt", "just written").apply { setLastModified(System.currentTimeMillis() - 60_000) }

        val result = files.cleanUnused(FileFolders.UPLOAD, cutoffMillis = null, inUse = setOf("avatar.png"))

        assertEquals(2, result.removed)
        assertEquals(1, result.keptInUse)
        assertEquals("his face", avatar.readText())
        assertNotNull(repo.getByPath("${FileFolders.UPLOAD}/avatar.png"))
        assertFalse(old.exists())
        assertFalse(loose.exists())
        assertNull("gone from the Files list at once", repo.getByPath("${FileFolders.UPLOAD}/old.png"))
        assertEquals("just written", fresh.readText())
        assertNotNull(repo.getByPath("${FileFolders.UPLOAD}/fresh.txt"))

        assertEquals(1, files.restoreChatFiles(listOf(Uri.fromFile(old))))
        assertEquals("an old upload", old.readText())
    }

    @Test
    fun `undoing a clean puts the files and their rows back`() = runBlocking {
        val old = upload("old.png", "an old upload").apply { setLastModified(LONG_AGO) }

        val result = files.cleanUnused(FileFolders.UPLOAD, cutoffMillis = null, inUse = emptySet())
        assertEquals(1, files.restoreCleaned(result))

        assertEquals("an old upload", old.readText())
        assertEquals("old.png", repo.getByPath("${FileFolders.UPLOAD}/old.png")?.displayName)
    }

    @Test
    fun `clean with a range leaves newer files`() = runBlocking {
        // upload() gives every row createdAt = 1; the file on disk is newer than the cutoff too.
        val fresh = upload("fresh.png", "today").apply { setLastModified(5_000L) }

        val result = files.cleanUnused(FileFolders.UPLOAD, cutoffMillis = 1L, inUse = emptySet())

        assertEquals(0, result.removed)
        assertTrue(fresh.exists())
    }

    @Test
    fun `the clean undo ends before the purge and says when nothing came back`() {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        val page = File(dir, "app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingFilesPage.kt").readText()
        assertTrue("the toast ends before the purge", page.contains("duration = if (result.removed == 0) ToasterDefaults.DurationDefault else FilesManager.CLEAN_UNDO_TOAST_MS.milliseconds"))
        assertTrue("a late Undo says nothing was left", page.contains("R.string.setting_files_page_clean_nothing_to_restore"))
        assertTrue(FilesManager.CLEAN_UNDO_TOAST_MS < FilesManager.CHAT_TRASH_RETENTION_MS)
        // QueuedInputStoreTest checks that the kept parts name their files; this pins that
        // Clean reads them, so a message queued before the app closed keeps its attachment.
        assertTrue("Clean keeps what a kept queued message names", page.contains("queuedInputStore.allParts().forEach { collectFileNames(it, inUse) }"))
    }

    @Test
    fun `an incognito delete skips the trash`() = runBlocking {
        val photo = upload("secret.png", "bytes")

        files.deleteChatFiles(listOf(Uri.fromFile(photo)), immediate = true)

        assertFalse(photo.exists())
        assertEquals(0, files.restoreChatFiles(listOf(Uri.fromFile(photo))))
        assertTrue(File(context.filesDir, FileFolders.CHAT_TRASH).walkTopDown().none { it.isFile })
    }
}

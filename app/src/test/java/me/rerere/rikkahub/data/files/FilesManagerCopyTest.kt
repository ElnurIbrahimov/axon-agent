package me.rerere.rikkahub.data.files

import android.app.Application
import android.net.Uri
import androidx.room.Room
import java.io.File
import kotlinx.coroutines.cancel
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.FilesRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A picked file is copied into the chat's upload folder. One that cannot be read (deleted before
 * the copy ran, as a cropped photo was) used to leave an empty file behind there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FilesManagerCopyTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = AppScope()
    private lateinit var db: AppDatabase
    private lateinit var files: FilesManager

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        files = FilesManager(context, FilesRepository(db.managedFileDao()), scope)
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
    }

    private val uploads get() = File(context.filesDir, FileFolders.UPLOAD).listFiles().orEmpty().toList()

    @Test
    fun `a file that is gone leaves nothing behind in the upload folder`() {
        val gone = File(context.cacheDir, "crop_output_1.jpg")
        assertTrue(!gone.exists())

        val copied = files.createChatFilesByContents(listOf(Uri.fromFile(gone)))

        assertEquals(emptyList<Uri>(), copied)
        assertEquals(emptyList<File>(), uploads)
    }

    @Test
    fun `a readable file is copied`() {
        val photo = File(context.cacheDir, "camera_1.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        val copied = files.createChatFilesByContents(listOf(Uri.fromFile(photo)))

        assertEquals(1, copied.size)
        assertEquals(listOf(3L), uploads.map { it.length() })
    }
}

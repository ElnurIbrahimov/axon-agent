package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import androidx.paging.PagingSource
import androidx.room.Room
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.GenMediaDAO
import me.rerere.rikkahub.data.db.entity.GenMediaEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.data.repository.GenMediaRepository
import me.rerere.videogen.image.ImageGenerationProviderSetting
import me.rerere.videogen.media.MediaBytes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Fix round 1, m6: bookkeeping runs after the paid call and never turns a paid result into a
 * failure. A gallery that can't be written still returns the image he paid for, saved and verified.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PaidBookkeepingTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = AppScope()
    private lateinit var db: AppDatabase
    private lateinit var files: FilesManager

    private val brokenGallery = GenMediaRepository(object : GenMediaDAO {
        override fun getAll(): PagingSource<Int, GenMediaEntity> = error("disk full")
        override suspend fun getAllMedia(): List<GenMediaEntity> = error("disk full")
        override suspend fun insert(media: GenMediaEntity): Unit = error("disk full")
        override suspend fun existsByPath(path: String): Boolean = error("disk full")
        override suspend fun delete(id: Int): Unit = error("disk full")
    })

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

    @Test
    fun `a gallery that can't be written still returns the paid image`() = runBlocking {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0)
        val parts = serviceImageParts(
            ImageGenerationProviderSetting.Flux("k"),
            listOf(MediaBytes(png, "image/png")),
            "a fox",
            GenMediaEntity.TYPE_IMAGE_GENERATION,
            null,
            "image",
            files,
            brokenGallery,
            "chat-1",
        )
        val image = parts.filterIsInstance<UIMessagePart.Image>().single()
        assertTrue(File(image.url.removePrefix("file://")).isFile)
        val result = parts.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(result, result.contains("\"effect\":\"verified\""))
        assertEquals(false, result.contains("generation_failed"))
    }
}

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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Deleting a chat deletes the files its messages point at. Some of those are the owner's
 * originals: `show_image` shows a gallery photo in place (`file:///sdcard/DCIM/...`) and Telegram
 * inbox images live in Downloads. Only files in the app's own chat folders may go with a chat.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FilesManagerChatOwnedDeleteTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = AppScope()
    private lateinit var db: AppDatabase
    private lateinit var files: FilesManager
    private lateinit var outside: File

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        files = FilesManager(context, FilesRepository(db.managedFileDao()), scope)
        outside = File(context.cacheDir.parentFile, "sdcard/DCIM/Camera").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
    }

    private fun file(dir: File, name: String) = File(dir, name).apply {
        parentFile?.mkdirs()
        writeText("bytes of $name")
    }

    private fun uri(file: File): Uri = Uri.fromFile(file)

    @Test
    fun `a chat upload is deleted with its chat`() {
        val upload = file(File(context.filesDir, FileFolders.UPLOAD), "a.png")

        files.deleteChatFiles(listOf(uri(upload)))

        assertFalse(upload.exists())
    }

    @Test
    fun `the owner's original photo outside the app survives`() {
        val original = file(outside, "IMG_20261106.jpg")

        files.deleteChatFiles(listOf(uri(original)))

        assertTrue("a show_image original must outlive the chat", original.exists())
    }

    @Test
    fun `a credential store referenced by a crafted part survives`() {
        val prefs = file(File(context.filesDir, "datastore"), "tool_approval.preferences_pb")
        val sneaky = uri(File(File(context.filesDir, FileFolders.UPLOAD), "../datastore/tool_approval.preferences_pb"))

        files.deleteChatFiles(listOf(uri(prefs), sneaky))

        assertTrue(prefs.exists())
    }

    @Test
    fun `other app folders survive`() {
        val skill = file(File(context.filesDir, FileFolders.SKILLS), "weather/SKILL.md")
        val note = file(File(context.filesDir, FileFolders.AGENT_HOME), "notes.md")

        files.deleteChatFiles(listOf(uri(skill), uri(note)))

        assertTrue(skill.exists())
        assertTrue(note.exists())
    }

    @Test
    fun `fix round 1, m11, a paid video outlives the chat that asked for it`() {
        // The gallery lists a video while its file is there (ImgGenVM.loadGeneratedVideos), so the
        // file staying is the gallery entry staying.
        val video = file(File(context.filesDir, FileFolders.VIDEOS), "video_abc_1.mp4")

        files.deleteChatFiles(listOf(uri(video)), immediate = true)

        assertTrue("the paid video stays in the gallery", video.exists())
        assertFalse("nor is it moved to the chat trash", File(File(context.filesDir, FileFolders.CHAT_TRASH), "videos/video_abc_1.mp4").exists())
    }
}

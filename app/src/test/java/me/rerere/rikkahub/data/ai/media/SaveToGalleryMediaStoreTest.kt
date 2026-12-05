package me.rerere.rikkahub.data.ai.media

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * X4: "Save to gallery" puts a finished video in the phone's Movies and a song in its Music,
 * through MediaStore: a pending row, the bytes, then the row made visible.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SaveToGalleryMediaStoreTest {

    /** A stand-in for the phone's media store: rows with their values, and a file per row. */
    class FakeMediaStore : ContentProvider() {
        val rows = linkedMapOf<Uri, ContentValues>()
        private val dir by lazy { File(context!!.cacheDir, "fake-media").apply { mkdirs() } }

        override fun onCreate() = true
        override fun insert(uri: Uri, values: ContentValues?): Uri {
            val row = Uri.withAppendedPath(uri, (rows.size + 1).toString())
            rows[row] = ContentValues(values)
            return row
        }
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
            val row = rows[uri] ?: return 0
            values?.let { row.putAll(it) }
            return 1
        }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = if (rows.remove(uri) != null) 1 else 0
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(File(dir, uri.lastPathSegment!!), ParcelFileDescriptor.parseMode(mode))
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
            MatrixCursor(arrayOf("_id"))
        override fun getType(uri: Uri): String? = null
        fun bytes(uri: Uri): ByteArray = File(dir, uri.lastPathSegment!!).readBytes()
    }

    private val app get() = RuntimeEnvironment.getApplication()

    // FileProvider's root check assumes '/' separators, so on a Windows JVM a stand-in builds the uri.
    private val realUri = me.rerere.rikkahub.data.ai.media.MediaExport.contentUri

    @org.junit.Before
    fun standInForFileProvider() {
        me.rerere.rikkahub.data.ai.media.MediaExport.contentUri = { context, file ->
            android.net.Uri.parse("content://${context.packageName}.fileprovider/upload/${file.name}")
        }
    }

    @org.junit.After
    fun restoreFileProvider() {
        me.rerere.rikkahub.data.ai.media.MediaExport.contentUri = realUri
    }

    @Test
    fun `a video goes to Movies and a song to Music, visible once written`() {
        val store = Robolectric.setupContentProvider(FakeMediaStore::class.java, MediaStore.AUTHORITY)
        val video = File(app.filesDir, "videos/video_1.mp4").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val song = File(app.filesDir, "music/song_1.mp3").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(9, 8, 7)) }

        val videoUri = MediaExport.saveToGallery(app, video, "video/mp4", MediaExport.Shelf.MOVIES)
        val songUri = MediaExport.saveToGallery(app, song, "audio/mpeg", MediaExport.Shelf.MUSIC)

        val videoRow = store.rows[videoUri]!!
        assertTrue(videoUri.toString(), videoUri.toString().startsWith(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY).toString()))
        assertEquals("video_1.mp4", videoRow.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))
        assertEquals("video/mp4", videoRow.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertEquals("Movies/Axon", videoRow.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
        assertEquals("visible once written", 0, videoRow.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), store.bytes(videoUri))

        val songRow = store.rows[songUri]!!
        assertTrue(songUri.toString(), songUri.toString().startsWith(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY).toString()))
        assertEquals("Music/Axon", songRow.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
        assertArrayEquals(byteArrayOf(9, 8, 7), store.bytes(songUri))
    }

    @Test
    fun `an empty file is not saved`() {
        Robolectric.setupContentProvider(FakeMediaStore::class.java, MediaStore.AUTHORITY)
        val empty = File(app.filesDir, "videos/empty.mp4").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(0)) }
        val failure = runCatching { MediaExport.saveToGallery(app, empty, "video/mp4", MediaExport.Shelf.MOVIES) }.exceptionOrNull()
        assertTrue("got $failure", failure is IllegalArgumentException)
    }

    @Test
    fun `the open intent plays the file itself through the app's file provider`() {
        val video = File(app.filesDir, "videos/video_2.mp4").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1)) }
        val intent = MediaExport.viewIntent(app, video, "video/mp4")
        assertEquals(android.content.Intent.ACTION_VIEW, intent.action)
        assertEquals("video/mp4", intent.type)
        assertEquals("${app.packageName}.fileprovider", intent.data!!.authority)
        assertTrue(intent.flags and android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }
}

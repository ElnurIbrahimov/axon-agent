package me.rerere.rikkahub.videogen

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** X4: tapping "Video ready" plays the video itself (ACTION_VIEW), not the app's home screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VideoDoneNotificationTest {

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

    private fun row(status: String, localPath: String?) = VideoGenTaskEntity(
        id = "task-1", provider = "fal", taskId = "t", modelId = "m", prompt = "a fox", paramsJson = "{}",
        status = status, localPath = localPath, createdAt = 0, updatedAt = 0,
    )

    private fun tapIntent(): Intent {
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val posted = shadowOf(manager).allNotifications.single()
        return shadowOf(posted.contentIntent).savedIntent
    }

    @Test
    fun `a finished video opens in a player`() {
        val file = File(app.filesDir, "videos/video_task_1.mp4").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2)) }
        assertTrue(VideoGenNotifier.notify(app, row(VideoGenTaskEntity.STATUS_SUCCEEDED, file.absolutePath)))
        val intent = tapIntent()
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("video/mp4", intent.type)
        assertEquals("${app.packageName}.fileprovider", intent.data!!.authority)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    @Test
    fun `a failed video still opens the app`() {
        assertTrue(VideoGenNotifier.notify(app, row(VideoGenTaskEntity.STATUS_FAILED, null)))
        assertEquals(me.rerere.rikkahub.RouteActivity::class.java.name, tapIntent().component!!.className)
    }
}

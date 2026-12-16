package me.rerere.rikkahub.service

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.media.MediaMetadataRetriever
import android.os.Looper
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.ShadowMediaPlayer

/**
 * play_media with a stream and no title: the tags used to be read from the source on the main
 * thread before startForeground. For an http source that read is a network fetch, so a slow URL
 * blocked the main thread past the start-foreground deadline (an app crash). The real service here;
 * the metadata reader is Robolectric's, recording which thread opened the source and whether the
 * service was already in the foreground.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, shadows = [MediaPlaybackStartTest.RecordingRetriever::class])
class MediaPlaybackStartTest {

    data class SourceOpened(val source: String, val thread: Thread, val foregroundAlready: Boolean)

    @Implements(MediaMetadataRetriever::class)
    class RecordingRetriever : ShadowMediaMetadataRetriever() {
        @Implementation
        override fun setDataSource(path: String) {
            val service = MediaPlaybackService.instance
            opened += SourceOpened(path, Thread.currentThread(), service != null && shadowOf(service).lastForegroundNotification != null)
            super.setDataSource(path)
        }

        companion object {
            val opened = CopyOnWriteArrayList<SourceOpened>()
        }
    }

    private val context: Application get() = RuntimeEnvironment.getApplication()
    private val stream = "https://radio.example.net/live/stream.mp3"

    @Before
    fun setUp() {
        RecordingRetriever.opened.clear()
        ShadowMediaMetadataRetriever.addMetadata(stream, MediaMetadataRetriever.METADATA_KEY_TITLE, "Night Song")
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(60_000, 0) }
    }

    @After
    fun tearDown() {
        ShadowMediaMetadataRetriever.reset()
        ShadowMediaPlayer.resetStaticState()
    }

    private fun awaitOpened(): SourceOpened {
        val deadline = System.currentTimeMillis() + 5_000
        while (RecordingRetriever.opened.isEmpty() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        return RecordingRetriever.opened.firstOrNull() ?: error("the source's tags were never read")
    }

    private fun title(n: Notification?): String? = n?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()

    @Test
    fun `the service is in the foreground before the stream is opened, and the main thread never opens it`() {
        val controller = Robolectric.buildService(
            MediaPlaybackService::class.java,
            MediaPlaybackService.buildPlayIntent(context, stream),
        ).create().startCommand(0, 1)
        val service = controller.get()
        assertNotNull("startForeground came with the start", shadowOf(service).lastForegroundNotification)

        val opened = awaitOpened()
        assertEquals(stream, opened.source)
        assertNotEquals("the tags are read off the main thread", Looper.getMainLooper().thread, opened.thread)
        assertTrue("the service was already in the foreground", opened.foregroundAlready)

        // The tags land on the card once read.
        val deadline = System.currentTimeMillis() + 5_000
        while (service.currentTitle == null && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertEquals("Night Song", service.currentTitle)
        assertEquals("Night Song", title(shadowOf(service).lastForegroundNotification))
        controller.destroy()
    }

    @Test
    fun `a title given by the caller is kept and the source is not opened for it`() {
        val controller = Robolectric.buildService(
            MediaPlaybackService::class.java,
            MediaPlaybackService.buildPlayIntent(context, stream, title = "My pick", artist = "A", album = "B"),
        ).create().startCommand(0, 1)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("My pick", title(shadowOf(controller.get()).lastForegroundNotification))
        assertTrue(RecordingRetriever.opened.isEmpty())
        controller.destroy()
    }

    @Test
    fun `the card is ongoing only while playing, is left stopped at the end and goes with the service`() {
        val nm = context.getSystemService(NotificationManager::class.java)
        // A stream takes a moment to prepare: the buffering card is up meanwhile.
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(60_000, 500) }
        val controller = Robolectric.buildService(
            MediaPlaybackService::class.java,
            MediaPlaybackService.buildPlayIntent(context, stream, title = "T", artist = "A", album = "B"),
        ).create().startCommand(0, 1)
        val service = controller.get()
        assertFalse("buffering is not ongoing", isOngoing(shadowOf(service).lastForegroundNotification))

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
        assertTrue("prepared and playing", service.isPlaying)
        assertTrue("playing is ongoing", isOngoing(shadowOf(service).lastForegroundNotification))

        // Play to the end: a stopped, dismissible card stays behind.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61))
        assertFalse(service.isPlaying)
        val stopped = shadowOf(nm).getNotification(MediaPlaybackService.NOTIFICATION_ID)
        assertNotNull("the stopped card is re-posted", stopped)
        assertFalse("and can be swiped away", isOngoing(stopped))

        controller.destroy()
        assertNull("the service never leaves its card behind", shadowOf(nm).getNotification(MediaPlaybackService.NOTIFICATION_ID))
    }

    @Test
    fun `a headset button after the service was gone enters the foreground, then stops with nothing to play`() {
        // MediaButtonReceiver starts the service with startForegroundService; a resume with no
        // player used to return without startForeground, which Android 12+ answers with a crash.
        val button = android.content.Intent(android.content.Intent.ACTION_MEDIA_BUTTON)
            .setClass(context, MediaPlaybackService::class.java)
            .putExtra(
                android.content.Intent.EXTRA_KEY_EVENT,
                android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PLAY),
            )
        val controller = Robolectric.buildService(MediaPlaybackService::class.java, button).create().startCommand(0, 1)
        shadowOf(Looper.getMainLooper()).idle()
        val service = shadowOf(controller.get())
        // The card it posted is gone again (stopForeground clears Robolectric's record of it); the id stays.
        assertEquals("the start went to the foreground, as Android requires", MediaPlaybackService.NOTIFICATION_ID, service.lastForegroundNotificationId)
        assertTrue("nothing to play: the service stops", service.isStoppedBySelf)
        assertTrue("and takes its card down", service.isForegroundStopped)
        controller.destroy()
    }

    private fun isOngoing(n: Notification?): Boolean = n != null && (n.flags and Notification.FLAG_ONGOING_EVENT) != 0
}

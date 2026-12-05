package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * ffmpeg runs as Termux, which cannot read Axon's own storage, so recording then transcribing
 * failed with Permission denied; and a file in Termux's home was refused as another app's sandbox.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TranscribeStagingTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Test
    fun `a recording in Axon's own storage is copied into Termux first`() {
        val recording = File(app.cacheDir, "recordings/a.m4a").absolutePath
        assertTrue(TranscribeStaging.isAxonPrivate(app, recording))
        assertTrue(TranscribeStaging.isAxonPrivate(app, "/data/user/0/${app.packageName}/files/workspace/x.ogg"))
    }

    @Test
    fun `shared storage and Termux's home are read where they are`() {
        assertFalse(TranscribeStaging.isAxonPrivate(app, "/sdcard/Download/telegram_inbox/1/voice.ogg"))
        assertTrue(TranscribeStaging.isTermuxPath("/data/data/com.termux/files/home/voice.ogg"))
        assertFalse(TranscribeStaging.isAxonPrivate(app, "/data/data/com.termux/files/home/voice.ogg"))
    }

    @Test
    fun `Termux without storage access gets the termux-setup-storage advice`() {
        assertTrue(TranscribeStaging.needsStorageAccess("/sdcard/a.ogg", "/sdcard/a.ogg: Permission denied"))
        assertFalse(TranscribeStaging.needsStorageAccess("/sdcard/a.ogg", "Invalid data found when processing input"))
        assertFalse(TranscribeStaging.needsStorageAccess("/data/data/com.termux/files/home/a.ogg", "Permission denied"))
    }

    @Test
    fun `the temp files are removed by quoted path`() {
        assertTrue(
            TranscribeStaging.cleanupCommand(listOf("/x/it's.m4a", "/x/b.wav"))
                .contains("rm -f '/x/it'\\''s.m4a' '/x/b.wav'"),
        )
    }
}

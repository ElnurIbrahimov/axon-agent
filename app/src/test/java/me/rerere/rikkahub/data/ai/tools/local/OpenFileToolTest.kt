package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import android.content.Intent
import android.os.Environment
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * open_file handed shared-storage files to the viewer as file:// URIs, which Android 7+ refuses
 * to let leave the app (FileUriExposedException), so every /sdcard file failed to open. Files now
 * go through the FileProvider as content:// URIs with a read grant.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OpenFileToolTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `a shared-storage file opens through a content URI with a read grant`() = runBlocking {
        // FileProvider (the AndroidX class, not ours) matches a file to its roots with '/'
        // separators, so on a Windows host no root ever matches. This one stays skipped on
        // Windows; it is the only remaining Windows skip among the file-tool suites.
        org.junit.Assume.assumeFalse("FileProvider roots need '/' paths", File.separatorChar == '\\')
        val file = File(Environment.getExternalStorageDirectory(), "Download/report.pdf").apply {
            parentFile?.mkdirs()
            writeText("%PDF-1.4")
        }

        val out = openFileTool(context).execute(buildJsonObject { put("path", file.absolutePath) })

        val text = out.filterIsInstance<UIMessagePart.Text>().joinToString { it.text }
        val started = shadowOf(context).nextStartedActivity
        assertTrue(text, started != null)
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals("content", started.data?.scheme)
        assertTrue("the viewer may read it", started.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }
}

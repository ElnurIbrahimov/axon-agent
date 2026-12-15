package me.rerere.rikkahub.data.export

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Exporting mode injections or a lorebook to a file wrote from a composition scope with no
 * catch: a provider that refused the file, could not open it or ran out of room crashed the app.
 * Now he is told in a toast and the app stays up.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ExportWriteFailureTest {
    @get:Rule val compose = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()

    private val serializer = object : ExportSerializer<String> {
        override val type = "test"
        override fun export(data: String) = ExportData(type = type, data = JsonPrimitive(data))
        override fun import(context: Context, uri: Uri): Result<String> = Result.success("")
    }

    private fun exporter(): ExporterState<String> {
        var state: ExporterState<String>? = null
        compose.setContent { state = rememberExporter("lorebook", serializer) }
        compose.waitForIdle()
        return state!!
    }

    private fun toastAfter(write: () -> Unit): String {
        write()
        // The toast is posted to the main looper, which Robolectric runs only when asked.
        compose.waitUntil(timeoutMillis = 5_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            ShadowToast.getTextOfLatestToast() != null
        }
        return ShadowToast.getTextOfLatestToast()
    }

    @Test
    fun `a disk that fills up mid-write shows a message instead of crashing`() {
        val uri = Uri.parse("content://documents.test/full.json")
        shadowOf(app.contentResolver).registerOutputStream(
            uri,
            object : OutputStream() {
                override fun write(b: Int) {
                    throw IOException("No space left on device")
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    throw IOException("No space left on device")
                }
            },
        )
        val state = exporter()

        val shown = toastAfter { state.writeToUri(uri) }

        assertEquals("Could not save the file: No space left on device", shown)
    }

    @Test
    fun `a provider that refuses the file shows a message instead of crashing`() {
        val uri = Uri.parse("content://documents.test/refused.json")
        shadowOf(app.contentResolver).registerOutputStreamSupplier(uri) { throw SecurityException("Permission denial") }
        val state = exporter()

        val shown = toastAfter { state.writeToUri(uri) }

        assertEquals("Could not save the file: Permission denial", shown)
    }

    @Test
    fun `a file the provider takes is written`() {
        val uri = Uri.parse("content://documents.test/ok.json")
        val written = ByteArrayOutputStream()
        shadowOf(app.contentResolver).registerOutputStream(uri, written)
        val state = exporter()

        state.writeToUri(uri)
        compose.waitUntil(timeoutMillis = 5_000) { written.size() > 0 }

        assertEquals(state.value, written.toString(Charsets.UTF_8.name()))
    }
}

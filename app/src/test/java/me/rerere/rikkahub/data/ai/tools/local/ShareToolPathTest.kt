package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.documents.ShareablePaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * D8: share(path) hands a made file to another app: through the FileProvider, as EXTRA_STREAM,
 * with its real MIME type, and only from Documents/Axon, the chat files or a workspace's files/.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ShareToolPathTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private val documents get() = File(app.filesDir, "Documents/Axon")
    private fun roots() = ShareablePaths.roots(app.filesDir, documents)

    private fun share(path: String): Pair<String, Intent?> = runBlocking {
        val args = kotlinx.serialization.json.buildJsonObject { put("path", kotlinx.serialization.json.JsonPrimitive(path)) }
        // FileProvider matches its roots with '/', so on a Windows test host it finds none: the URI
        // is built the way the provider names a filesDir file (root "upload", path under filesDir).
        val uriFor = { file: File ->
            Uri.parse("content://${app.packageName}.fileprovider/upload/" + file.relativeTo(app.filesDir).invariantSeparatorsPath)
        }
        val text = shareTool(app, roots = ::roots, uriFor = uriFor).execute(args)
            .filterIsInstance<UIMessagePart.Text>().single().text
        text to shadowOf(app).nextStartedActivity
    }

    @Test
    fun sharesADocumentAsAStreamWithItsRealMime() {
        val docx = File(documents.apply { mkdirs() }, "Hesabat.docx").apply { writeBytes(byteArrayOf(1, 2)) }

        val (result, started) = share(docx.path)

        assertNull(result, Json.parseToJsonElement(result).jsonObject["error"])
        val inner = started!!.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
        assertEquals(Intent.ACTION_SEND, inner.action)
        assertEquals("application/vnd.openxmlformats-officedocument.wordprocessingml.document", inner.type)
        val stream = inner.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)!!
        assertEquals("content", stream.scheme)
        assertEquals("${app.packageName}.fileprovider", stream.authority)
        assertTrue(inner.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    @Test
    fun chatFilesAndWorkspaceFilesAreAllowed() {
        val upload = File(File(app.filesDir, "upload").apply { mkdirs() }, "abc.pdf").apply { writeBytes(byteArrayOf(1)) }
        val workspace = File(File(app.filesDir, "workspaces/w1/files").apply { mkdirs() }, "report.csv").apply { writeText("a,b") }

        assertTrue(ShareablePaths.resolve(upload.path, roots()) is ShareablePaths.Resolution.Allowed)
        val csv = ShareablePaths.resolve(workspace.path, roots())
        assertTrue(csv is ShareablePaths.Resolution.Allowed)
        assertEquals("text/csv", (csv as ShareablePaths.Resolution.Allowed).mime)
    }

    @Test
    fun refusedPathsOpenNothing() {
        val rootfs = File(File(app.filesDir, "workspaces/w1/linux/etc").apply { mkdirs() }, "shadow").apply { writeText("x") }
        val settings = File(File(app.filesDir, "datastore").apply { mkdirs() }, "settings.preferences_pb").apply { writeText("x") }
        val cache = File(app.cacheDir, "secret.txt").apply { writeText("x") }
        for (path in listOf(rootfs.path, settings.path, cache.path, File(documents, "../../datastore/settings.preferences_pb").path, "/proc/self/environ", "relative.pdf")) {
            val (result, started) = share(path)
            val error = Json.parseToJsonElement(result).jsonObject["error"]?.jsonPrimitive?.content
            assertEquals(path, "path_not_shareable", error)
            assertNull(path, started)
        }
    }

    @Test
    fun theOtherAppReadsACopyMadeWhenThePathWasChecked() {
        // Z1-B minor: the check read the canonical path, then the raw path went to FileProvider; a
        // link swapped in before he picked the target would hand over another file.
        val docx = File(documents.apply { mkdirs() }, "Plan.docx").apply { writeText("first") }
        var handed: File? = null
        val uriFor = { file: File -> handed = file; Uri.parse("content://${app.packageName}.fileprovider/cache/x") }
        val args = kotlinx.serialization.json.buildJsonObject { put("path", kotlinx.serialization.json.JsonPrimitive(docx.path)) }
        runBlocking { shareTool(app, roots = ::roots, uriFor = uriFor).execute(args) }
        val copy = handed!!
        assertTrue(copy.path, copy.canonicalPath.startsWith(File(app.cacheDir, "share-staging").canonicalPath))
        docx.writeText("swapped")
        assertEquals("first", copy.readText(Charsets.UTF_8))
    }
}

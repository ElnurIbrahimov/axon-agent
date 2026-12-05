package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A content:// write truncates the document in place, and a granted tree can be his safe-backup
 * folder: a document that holds data is refused without overwrite=true, and with it its old bytes
 * go to the agent trash first. A copy from a content:// source onto a local file follows the
 * local overwrite rule (delete floor, trash) instead of truncating it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ContentOverwriteTrashTest {

    @get:Rule val posixPaths = me.rerere.rikkahub.testsupport.PosixPathRule()

    @get:Rule val agentTrash = me.rerere.rikkahub.testsupport.AgentTrashRule()

    @get:Rule val tmp = TemporaryFolder()

    private val context get() = RuntimeEnvironment.getApplication()

    private val doc = "content://com.android.externalstorage.documents/document/primary%3ADocuments%2Fnotes.txt"

    /** The provider serves [old] on every read and records what a write sends. */
    private fun provide(uri: String, old: String): ByteArrayOutputStream {
        val written = ByteArrayOutputStream()
        val resolver = shadowOf(context.contentResolver)
        resolver.registerInputStreamSupplier(Uri.parse(uri)) { ByteArrayInputStream(old.toByteArray()) }
        resolver.registerOutputStream(Uri.parse(uri), written)
        return written
    }

    private fun parse(parts: List<UIMessagePart>): JsonObject =
        Json.parseToJsonElement(parts.filterIsInstance<UIMessagePart.Text>().first().text).jsonObject

    private fun writeText(args: String): JsonObject = runBlocking {
        @Suppress("UNCHECKED_CAST")
        parse(writeTextFileTool(context).execute(Json.parseToJsonElement(args)) as List<UIMessagePart>)
    }

    private fun trashed(name: String) = agentTrash.trash.walkTopDown().filter { it.isFile && it.name == name }.map { it.readText(Charsets.UTF_8) }.toList()

    @Test fun `an existing document that cannot be opened is never truncated`() {
        // An offline cloud tree answers every read with FileNotFoundException, and the provider
        // gives no size: that is no proof it is empty.
        val written = ByteArrayOutputStream()
        val resolver = shadowOf(context.contentResolver)
        resolver.registerInputStreamSupplier(Uri.parse(doc)) { throw java.io.FileNotFoundException("offline") }
        resolver.registerOutputStream(Uri.parse(doc), written)

        assertEquals("file_exists", writeText("""{"path":"$doc","content":"x"}""")["error"]?.jsonPrimitive?.content)
        assertEquals("trash_failed", writeText("""{"path":"$doc","content":"x","overwrite":true}""")["error"]?.jsonPrimitive?.content)
        assertEquals("nothing was written", 0, written.size())
    }

    @Test fun `a content write truncates, and asks for w only where wt is unsupported`() {
        // The tree half of this rule (writeEntryToTree) needs a SAF tree; ArchiveToolsTest pins it.
        fun write(authority: String, refuseTruncate: RuntimeException?): Pair<ModeRecordingProvider, String> {
            val provider = Robolectric.buildContentProvider(ModeRecordingProvider::class.java).create(authority).get()
            provider.file = tmp.newFile().apply { writeText("his much longer old body") }
            provider.refuseTruncate = refuseTruncate
            ContentUriResolver.openOutput(context, "content://$authority/notes.txt")!!.use { it.write("new".toByteArray()) }
            return provider to provider.file.readText(Charsets.UTF_8)
        }

        val (truncating, body) = write("test.truncating", refuseTruncate = null)
        assertEquals(listOf("wt"), truncating.modes)
        assertEquals("no old tail is left", "new", body)

        for (refusal in listOf(IllegalArgumentException("no wt"), UnsupportedOperationException("no wt"))) {
            val (plain, _) = write("test.plain.${refusal.javaClass.simpleName}", refuseTruncate = refusal)
            assertEquals(refusal.javaClass.simpleName, listOf("wt", "w"), plain.modes)
        }
    }

    @Test fun `write_text_file refuses a document that holds data unless overwrite`() {
        val written = provide(doc, "his safe-backup notes")

        val refused = writeText("""{"path":"$doc","content":"x"}""")

        assertEquals("file_exists", refused["error"]?.jsonPrimitive?.content)
        assertEquals("nothing was written", 0, written.size())
        assertTrue(trashed("notes.txt").isEmpty())
    }

    @Test fun `write_text_file overwrite keeps the old document in the trash and says where`() {
        val written = provide(doc, "his safe-backup notes")

        val result = writeText("""{"path":"$doc","content":"the rewrite","overwrite":true}""")

        assertNull(result["error"])
        assertEquals("the rewrite", written.toString(Charsets.UTF_8.name()))
        assertEquals(listOf("his safe-backup notes"), trashed("notes.txt"))
        assertEquals("his safe-backup notes", File(result["replaced_to_trash"]!!.jsonPrimitive.content).readText(Charsets.UTF_8))
    }

    @Test fun `write_binary_file to a content uri follows the same rule`() {
        val written = provide(doc, "old bytes")
        val refuse = Json.parseToJsonElement("""{"path":"$doc","base64_content":"bmV3"}""").jsonObject
        assertEquals("file_exists", parse(writeBinaryFileContent(context, doc, refuse))["error"]?.jsonPrimitive?.content)
        assertEquals(0, written.size())

        val replace = Json.parseToJsonElement("""{"path":"$doc","base64_content":"bmV3","overwrite":true}""").jsonObject
        val result = parse(writeBinaryFileContent(context, doc, replace))

        assertEquals("new", written.toString(Charsets.UTF_8.name()))
        assertEquals(listOf("old bytes"), trashed("notes.txt"))
        assertNotNull(result["replaced_to_trash"])
    }

    @Test fun `copy from a content uri onto a local file keeps the old file in the trash`() {
        provide(doc, "from the usb stick")
        val local = tmp.newFile("notes.txt").apply { writeText("his local copy") }
        val refuse = Json.parseToJsonElement("{}").jsonObject

        val refused = parse(moveOrCopyContent(context, doc, local.invariantSeparatorsPath, refuse, deleteSrc = false))
        assertEquals("destination_exists", refused["error"]?.jsonPrimitive?.content)
        assertTrue(refused["detail"]!!.jsonPrimitive.content.contains("only replace it if the owner asked"))
        assertEquals("his local copy", local.readText(Charsets.UTF_8))

        val replace = Json.parseToJsonElement("""{"overwrite":true}""").jsonObject
        val result = parse(moveOrCopyContent(context, doc, local.invariantSeparatorsPath, replace, deleteSrc = false))

        assertEquals("from the usb stick", local.readText(Charsets.UTF_8))
        assertEquals(listOf("his local copy"), trashed("notes.txt"))
        assertEquals("his local copy", File(result["replaced_to_trash"]!!.jsonPrimitive.content).readText(Charsets.UTF_8))
    }
}

/** Serves one file and records the mode of every open; [refuseTruncate] answers "wt" the way some providers do. */
internal class ModeRecordingProvider : ContentProvider() {
    val modes = mutableListOf<String>()
    var refuseTruncate: RuntimeException? = null
    lateinit var file: File

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        modes += mode
        if (mode == "wt") refuseTruncate?.let { throw it }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}

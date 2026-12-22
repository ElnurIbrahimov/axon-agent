package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import android.content.pm.ProviderInfo
import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.provider.GuardedFileProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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
 * One rule for every file address: each tool that writes, copies, moves, extracts, deletes or
 * creates refuses a protected file by the app's own content:// address, as it does by its path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OwnAddressWriteRuleTest {

    @get:Rule val posixPaths = me.rerere.rikkahub.testsupport.PosixPathRule()

    @get:Rule val agentTrash = me.rerere.rikkahub.testsupport.AgentTrashRule()

    @get:Rule val tmp = TemporaryFolder()

    private val context get() = RuntimeEnvironment.getApplication()

    private val own = "content://${ContentUriSafetyGuard.OWN_FILE_PROVIDER_AUTHORITY}"

    /** An installed skill, a staged Forge skill, a workspace's AGENTS.md and its Linux root. */
    private val protectedAddresses = listOf(
        "$own/upload/skills/notes/SKILL.md",
        "$own/upload/forge/draft/SKILL.md",
        "$own/upload/workspaces/w1/files/AGENTS.md",
        "$own/upload/workspaces/w1/linux/etc/hosts",
        "$own/upload/%73kills%2Fnotes/./SKILL.md",
        "content://${ContentUriSafetyGuard.OWN_DOCUMENTS_AUTHORITY}/document/ws%2Fw1%2Fnotes.md",
    )

    /** Both spellings of the app's own files folder. */
    private val filesFolders = listOf(
        "/data/data/${BuildConfig.APPLICATION_ID}/files",
        "/data/user/0/${BuildConfig.APPLICATION_ID}/files",
    )

    /** Everything written to [uri], which holds [old] until then. */
    private fun provide(uri: String, old: String = ""): ByteArrayOutputStream {
        val written = ByteArrayOutputStream()
        val resolver = shadowOf(context.contentResolver)
        resolver.registerInputStreamSupplier(Uri.parse(uri)) { ByteArrayInputStream(old.toByteArray()) }
        resolver.registerOutputStream(Uri.parse(uri), written)
        return written
    }

    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject

    private fun parse(parts: List<UIMessagePart>): JsonObject =
        args(parts.filterIsInstance<UIMessagePart.Text>().first().text)

    @Suppress("UNCHECKED_CAST")
    private fun Tool.run(json: String): JsonObject =
        runBlocking { parse(execute(args(json)) as List<UIMessagePart>) }

    private fun JsonObject.error() = this["error"]?.jsonPrimitive?.content

    private fun localNote() = tmp.newFile().apply { writeText("a note") }.invariantSeparatorsPath

    private fun localZip(): String {
        val zip = tmp.newFile()
        ZipOutputStream(zip.outputStream()).use {
            it.putNextEntry(ZipEntry("SKILL.md"))
            it.write("entry".toByteArray())
            it.closeEntry()
        }
        return zip.invariantSeparatorsPath
    }

    @Test fun `every writing tool refuses a protected file by its own address`() {
        for (uri in protectedAddresses) {
            val written = provide(uri, old = "the text he approved")
            val answers = mapOf(
                "write_text_file" to writeTextFileTool(context).run("""{"path":"$uri","content":"x","overwrite":true}"""),
                "write_binary_file" to parse(writeBinaryFileContent(context, uri, args("""{"base64_content":"bmV3","overwrite":true}"""))),
                "copy_file" to parse(moveOrCopyContent(context, localNote(), uri, args("""{"overwrite":true}"""), deleteSrc = false)),
                "move_file" to parse(moveOrCopyContent(context, localNote(), uri, args("""{"overwrite":true}"""), deleteSrc = true)),
                "unzip_file" to unzipFileTool(context).run("""{"source":"${localZip()}","destination_dir":"$uri","overwrite":true}"""),
                "zip_files" to zipFilesTool(context).run("""{"sources":["${localNote()}"],"destination":"$uri","overwrite":true}"""),
                "delete_file" to parse(deleteFileContent(context, uri, args("{}"))),
                "create_directory" to parse(createDirectoryContent(context, uri, args("""{"name":"sub"}"""))),
                "move_file source" to parse(moveOrCopyContent(context, uri, File(tmp.root, "out.md").invariantSeparatorsPath, args("{}"), deleteSrc = true)),
            )
            for ((tool, answer) in answers) assertEquals("$tool on $uri", "path_protected", answer.error())
            assertEquals("nothing was written to $uri", 0, written.size())
        }
        assertTrue("nothing reached the trash", agentTrash.trash.walkTopDown().none { it.isFile })
    }

    @Test fun `a skill can still be read and copied out by its own address`() {
        val skill = protectedAddresses.first()
        provide(skill, old = "the text he approved")

        assertEquals("the text he approved", parse(readFileContent(context, skill, args("{}")))["content"]?.jsonPrimitive?.content)

        val out = File(tmp.root, "copy.md")
        assertNull(parse(moveOrCopyContent(context, skill, out.invariantSeparatorsPath, args("{}"), deleteSrc = false)).error())
        assertEquals("the text he approved", out.readText(Charsets.UTF_8))
    }

    @Test fun `an ordinary file under upload images is still written by its own address`() {
        val image = "$own/upload/images/note.txt"
        val text = provide(image)
        assertNull(writeTextFileTool(context).run("""{"path":"$image","content":"hello"}""").error())
        assertEquals("hello", text.toString(Charsets.UTF_8.name()))

        val binary = provide(image)
        assertNull(parse(writeBinaryFileContent(context, image, args("""{"base64_content":"bmV3"}"""))).error())
        assertEquals("new", binary.toString(Charsets.UTF_8.name()))

        val copied = provide(image)
        assertNull(parse(moveOrCopyContent(context, localNote(), image, args("{}"), deleteSrc = false)).error())
        assertEquals("a note", copied.toString(Charsets.UTF_8.name()))
    }

    @Test fun `a move to a content target checks its local source like any move`() {
        val target = "content://com.android.externalstorage.documents/document/primary%3Anotes.md"
        provide(target)
        for (files in filesFolders) for (source in listOf("skills/notes/SKILL.md", "forge/draft/SKILL.md", "upload/chat-photo.png")) {
            val moved = parse(moveOrCopyContent(context, "$files/$source", target, args("{}"), deleteSrc = true))
            assertEquals("move of $files/$source", "path_protected", moved.error())
            // A copy leaves the source where it is, so it stays allowed (this one just does not exist).
            val copied = parse(moveOrCopyContent(context, "$files/$source", target, args("{}"), deleteSrc = false))
            assertEquals("copy of $files/$source", "not_found", copied.error())
        }
    }

    @Test fun `a chat attachment is neither deleted, moved nor replaced by its own address`() {
        val photo = "$own/upload/upload/chat-photo.png"
        val written = provide(photo, old = "his photo")

        assertEquals("path_protected", parse(deleteFileContent(context, photo, args("{}"))).error())
        assertEquals(
            "path_protected",
            parse(moveOrCopyContent(context, photo, File(tmp.root, "out.png").invariantSeparatorsPath, args("{}"), deleteSrc = true)).error(),
        )
        assertEquals(
            "path_protected",
            parse(moveOrCopyContent(context, localNote(), photo, args("""{"overwrite":true}"""), deleteSrc = false)).error(),
        )
        assertEquals(
            "path_protected",
            zipFilesTool(context).run("""{"sources":["${localNote()}"],"destination":"$photo","overwrite":true}""").error(),
        )
        assertEquals(0, written.size())
    }

    @Test fun `the provider itself refuses to open or delete a protected file for writing`() {
        val authority = ContentUriSafetyGuard.OWN_FILE_PROVIDER_AUTHORITY
        // FileProvider refuses to start unless its manifest entry grants URI permissions, as the app's does.
        val entry = ProviderInfo().apply {
            this.authority = authority
            grantUriPermissions = true
        }
        val provider = Robolectric.buildContentProvider(GuardedFileProvider::class.java).create(entry).get()
        for (address in protectedAddresses.filter { it.startsWith(own) }) {
            val uri = Uri.parse(address)
            for (mode in listOf("w", "wt", "wa", "rw", "rwt")) {
                val refused = assertThrows("$mode $address", java.io.FileNotFoundException::class.java) { provider.openFile(uri, mode) }
                assertTrue(refused.message, "load into future prompts" in refused.message.orEmpty())
            }
            assertThrows("delete $address", SecurityException::class.java) { provider.delete(uri, null, null) }
        }
        // An address it cannot place is not let through either.
        assertThrows(java.io.FileNotFoundException::class.java) { provider.openFile(Uri.parse("$own/somewhere/a.txt"), "w") }
        assertNotNull(GuardedFileProvider.writeRefusal("$own/somewhere/a.txt"))
        // The app's own writers keep working: the camera's file, a picture, a workspace note.
        for (path in listOf("photos/1.jpg", "cache/photos/1.jpg", "upload/images/a.png", "upload/workspaces/w1/files/notes.md")) {
            assertNull(path, GuardedFileProvider.writeRefusal("$own/$path"))
        }
    }
}

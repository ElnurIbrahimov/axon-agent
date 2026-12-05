package me.rerere.rikkahub.data.ai.tools.local

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The shared overwrite rule for the tools that write a target which may already hold his data
 * (zip_files, ssh_download, a content:// write): refuse without overwrite=true, otherwise keep a
 * copy in the agent trash first, and replace nothing when that copy fails.
 */
class ReplaceCheckTest {

    @get:Rule val posixPaths = me.rerere.rikkahub.testsupport.PosixPathRule()

    @get:Rule val agentTrash = me.rerere.rikkahub.testsupport.AgentTrashRule()

    @get:Rule val tmp = TemporaryFolder()

    private fun bytes(text: String): () -> InputStream = { ByteArrayInputStream(text.toByteArray()) }

    @Test fun `a local target is refused without overwrite and kept in the trash with it`() {
        assertEquals(ReplaceCheck.Go(null), localReplaceCheck(File(tmp.root, "missing.zip"), overwrite = false))

        val existing = tmp.newFile("photos.zip").apply { writeText("his archive") }
        val refused = localReplaceCheck(existing, overwrite = false) as ReplaceCheck.Refuse
        assertEquals("file_exists", refused.code)
        assertTrue(refused.detail, refused.detail.contains("only replace it if the owner asked"))

        val go = localReplaceCheck(existing, overwrite = true) as ReplaceCheck.Go
        assertEquals("his archive", go.keptAt!!.readText(Charsets.UTF_8))
        assertEquals("the original stays until the tool replaces it", "his archive", existing.readText(Charsets.UTF_8))
    }

    @Test fun `a document that holds data is refused without overwrite and its bytes are kept with it`() {
        val refused = streamReplaceCheck("notes.txt", overwrite = false, open = bytes("his notes")) as ReplaceCheck.Refuse
        assertEquals("file_exists", refused.code)

        val go = streamReplaceCheck("notes.txt", overwrite = true, open = bytes("his notes")) as ReplaceCheck.Go
        assertEquals("notes.txt", go.keptAt!!.name)
        assertEquals("his notes", go.keptAt!!.readText(Charsets.UTF_8))
    }

    @Test fun `an empty document has nothing to lose, one that cannot be opened holds data`() {
        assertEquals(ReplaceCheck.Go(null), streamReplaceCheck("new.txt", overwrite = false, open = bytes("")))
        // FileNotFoundException is Android's catch-all for a failed provider open (an offline cloud
        // tree, a dead provider): without the provider's own word that it is empty, it holds data.
        val offline = streamReplaceCheck("notes.txt", overwrite = false) { throw FileNotFoundException("offline") } as ReplaceCheck.Refuse
        assertEquals("file_exists", offline.code)
        val noStream = streamReplaceCheck("notes.txt", overwrite = false) { null } as ReplaceCheck.Refuse
        assertEquals("file_exists", noStream.code)
        // With overwrite there is nothing to copy from, so nothing may be replaced.
        val cannotKeep = streamReplaceCheck("notes.txt", overwrite = true) { throw FileNotFoundException("offline") } as ReplaceCheck.Refuse
        assertEquals("trash_failed", cannotKeep.code)
    }

    @Test fun `only the provider's own word makes an unopenable document empty`() {
        assertEquals(
            "the provider says missing or 0 bytes",
            ReplaceCheck.Go(null),
            streamReplaceCheck("new.txt", overwrite = false, providerSaysEmpty = { true }) { throw FileNotFoundException("no such document") },
        )
        val askFailed = streamReplaceCheck("notes.txt", overwrite = false, providerSaysEmpty = { error("query failed") }) { null }
        assertEquals("an error is no answer", "file_exists", (askFailed as ReplaceCheck.Refuse).code)
    }

    @Test fun `a folder destination is refused before anything is copied`() {
        val folder = tmp.newFolder("photos").also { File(it, "a.jpg").writeText("his photo") }

        val refused = localReplaceCheck(folder, overwrite = true) as ReplaceCheck.Refuse

        assertEquals("is_directory", refused.code)
        assertTrue("nothing copied into the trash", agentTrash.trash.walkTopDown().none { it.isFile })
        assertEquals("his photo", File(folder, "a.jpg").readText(Charsets.UTF_8))
    }

    @Test fun `a document whose copy fails is not replaced`() {
        var opens = 0
        val flaky: () -> InputStream = {
            opens++
            if (opens == 1) ByteArrayInputStream("data".toByteArray()) else throw IOException("provider went away")
        }
        val refused = streamReplaceCheck("notes.txt", overwrite = true, open = flaky) as ReplaceCheck.Refuse
        assertEquals("trash_failed", refused.code)
        assertTrue(refused.detail.contains("nothing was replaced"))
        assertTrue("no half bucket left", agentTrash.trash.walkTopDown().none { it.isFile })

        // Unreadable is not empty: without overwrite it is refused, not truncated.
        val unreadable = streamReplaceCheck("notes.txt", overwrite = false) { throw IOException("busy") } as ReplaceCheck.Refuse
        assertEquals("file_exists", unreadable.code)
    }

    @Test fun `a content uri keeps its own file name in the trash`() {
        assertEquals("notes.txt", contentDocName("content://com.android.externalstorage.documents/document/primary%3ADocuments%2Fnotes.txt"))
        assertEquals("notes.txt", contentDocName("content://com.android.externalstorage.documents/tree/primary%3ADocuments/document/primary%3Anotes.txt"))
    }
}

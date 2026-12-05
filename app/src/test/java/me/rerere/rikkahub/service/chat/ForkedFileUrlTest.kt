package me.rerere.rikkahub.service.chat

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A fork copied every `file:` URL in the forked messages into uploads. With a crafted part (or a
 * show_image original) that put a credential store or a gallery photo where /api/files serves it.
 */
class ForkedFileUrlTest {

    private val filesDir: File = Files.createTempDirectory("files").toFile()
    private val copied = mutableListOf<String>()
    private val copy: (String) -> String? = { url -> copied += url; "file:///copied" }

    @Test
    fun `a chat upload is copied for the fork`() {
        val upload = File(filesDir, "upload/a.png").toURI().toString()
        assertEquals("file:///copied", forkedFileUrl(upload, filesDir, copy))
        assertEquals(listOf(upload), copied)
    }

    @Test
    fun `a credential store is never copied`() {
        val prefs = File(filesDir, "datastore/settings.preferences_pb").toURI().toString()
        assertEquals(prefs, forkedFileUrl(prefs, filesDir, copy))
        assertEquals(emptyList<String>(), copied)
    }

    @Test
    fun `a file outside the app keeps its URL and is not copied`() {
        val original = Files.createTempFile("IMG", ".jpg").toFile().toURI().toString()
        assertEquals(original, forkedFileUrl(original, filesDir, copy))
        assertEquals(emptyList<String>(), copied)
    }

    @Test
    fun `remote and data URLs pass through`() {
        assertEquals("https://x/y.png", forkedFileUrl("https://x/y.png", filesDir, copy))
        assertEquals(emptyList<String>(), copied)
    }
}

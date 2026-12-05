package me.rerere.rikkahub.data.sync.webdav

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A Depth-1 PROPFIND answers with the collection and its members, in no guaranteed order. The
 * client dropped the FIRST entry as "the collection itself", so on a server that lists a file
 * first that backup disappeared from the list (and from retention's view).
 */
class WebDavListSelfEntryTest {

    private fun entry(href: String, collection: Boolean = false) = WebDavResourceInfo(
        href = href,
        displayName = href.trimEnd('/').substringAfterLast('/'),
        contentLength = 0,
        contentType = "",
        lastModified = null,
        isCollection = collection,
    )

    private val folder = "https://dav.example.com/remote.php/dav/files/me/rikkahub_backups/"

    @Test
    fun `the collection is removed wherever the server puts it`() {
        val fileFirst = listOf(
            entry("/remote.php/dav/files/me/rikkahub_backups/backup_20261030_120000_a.zip"),
            entry("/remote.php/dav/files/me/rikkahub_backups/", collection = true),
            entry("/remote.php/dav/files/me/rikkahub_backups/backup_20261029_120000_b.zip"),
        )
        assertEquals(
            listOf("backup_20261030_120000_a.zip", "backup_20261029_120000_b.zip"),
            membersOf(fileFirst, folder).map { it.displayName },
        )
    }

    @Test
    fun `a listing without the collection entry loses nothing`() {
        val noSelf = listOf(entry("https://dav.example.com/remote.php/dav/files/me/rikkahub_backups/backup_20261030_120000_a.zip"))
        assertEquals(1, membersOf(noSelf, folder).size)
    }
}

package me.rerere.rikkahub.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A share may never make Axon copy its own private files into a chat (a confused deputy). */
class ShareUrisTest {
    private val app = "excp.rikkahub"

    @Test
    fun `another app's content uri is accepted`() {
        assertTrue(isSafeIncomingShareUri("content://media/external/images/media/42", app))
        assertTrue(isSafeIncomingShareUri("content://com.google.android.apps.photos.contentprovider/0/1/x", app))
    }

    @Test
    fun `file uris and this app's own providers are refused`() {
        assertFalse(isSafeIncomingShareUri("file:///data/user/0/$app/databases/rikka_hub.db", app))
        assertFalse(isSafeIncomingShareUri("file:///sdcard/Download/x.pdf", app))
        assertFalse(isSafeIncomingShareUri("content://$app.fileprovider/files/backups/auto/snapshot.zip", app))
        assertFalse(isSafeIncomingShareUri("content://$app.documents/root/x", app))
        assertFalse(isSafeIncomingShareUri("CONTENT://EXCP.RIKKAHUB.FILEPROVIDER/x", app))
    }

    @Test
    fun `garbage and other schemes are refused`() {
        assertFalse(isSafeIncomingShareUri("https://example.com/a.png", app))
        assertFalse(isSafeIncomingShareUri("not a uri at all %%", app))
        assertFalse(isSafeIncomingShareUri("content:///no-authority", app))
    }
}

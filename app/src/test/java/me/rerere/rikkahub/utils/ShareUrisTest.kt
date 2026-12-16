package me.rerere.rikkahub.utils

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A share may never make Axon copy its own private files into a chat (a confused deputy).
 * Robolectric, so the address is read by the real android.net.Uri, as ContentResolver reads it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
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
    fun `a user id in front of this app's provider is refused`() {
        // Android opens `N@authority` as user N's provider of that name: Axon's own FileProvider.
        assertFalse(isSafeIncomingShareUri("content://0@$app.fileprovider/upload/journal/2026-12-01.md", app))
        assertFalse(isSafeIncomingShareUri("content://10@$app.fileprovider/files/skills/x", app))
        // The same through percent-encoding, which ContentResolver decodes.
        assertFalse(isSafeIncomingShareUri("content://0%40$app.fileprovider/upload/x", app))
        assertFalse(isSafeIncomingShareUri("content://excp%2Erikkahub.fileprovider/upload/x", app))
        // Any user id is refused, even in front of another app's provider: a real share never has one.
        assertFalse(isSafeIncomingShareUri("content://0@media/external/images/media/42", app))
    }

    @Test
    fun `garbage and other schemes are refused`() {
        assertFalse(isSafeIncomingShareUri("https://example.com/a.png", app))
        assertFalse(isSafeIncomingShareUri("not a uri at all %%", app))
        assertFalse(isSafeIncomingShareUri("content:///no-authority", app))
    }
}

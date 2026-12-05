package me.rerere.rikkahub.di

import android.app.Application
import android.os.Environment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * C3: the workspace's /download is his Download folder, and its copies live where no backup
 * reaches (noBackupFilesDir): copies of his files must not end up in the app's backups.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WorkspaceDownloadWiringTest {

    @Test
    fun `the download folder is his Download folder and its copies are never backed up`() {
        val context = RuntimeEnvironment.getApplication()
        val (source, copies) = workspaceDownloadPaths(context)
        assertEquals(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), source)
        assertTrue(copies.path, copies.startsWith(context.noBackupFilesDir))
        assertFalse(copies.path, copies.startsWith(context.filesDir))
    }
}

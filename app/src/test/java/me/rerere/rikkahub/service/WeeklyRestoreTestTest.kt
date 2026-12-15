package me.rerere.rikkahub.service

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.sync.RestoreTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The weekly restore test only ever looked at `auto_` snapshots, which are off by default, so the
 * nightly safe backup he relies on was never opened at the current schema. Now the safe backup is
 * tested too, from either worker, and its failure is kept and posted like a snapshot's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WeeklyRestoreTestTest {

    private val context: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun `with no auto snapshots the safe backup is still tested, and its failure is kept and posted`() = runBlocking {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val failed = RestoreTest.Outcome(
            atMs = System.currentTimeMillis(),
            ok = false,
            chats = 0,
            snapshot = "axon_safe_20261212_030000.zip",
            detail = "the database does not open at the current schema",
        )
        var asked = 0

        runRestoreTestIfDue(context) { asked++; failed }

        assertEquals("the safe backup was tested", 1, asked)
        assertEquals(failed, RestoreTest.last(context))
        val posted = shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications
        assertEquals(1, posted.size)
    }

    @Test
    fun `a test already run this week does not run again`() = runBlocking {
        RestoreTest.save(context, RestoreTest.Outcome(atMs = System.currentTimeMillis(), ok = true, chats = 2, snapshot = "a.zip"))
        var asked = 0

        runRestoreTestIfDue(context) { asked++; null }

        assertEquals(0, asked)
    }
}

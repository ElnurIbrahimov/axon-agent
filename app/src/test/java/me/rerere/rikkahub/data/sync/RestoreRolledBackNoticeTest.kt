package me.rerere.rikkahub.data.sync

import android.app.Application
import java.io.IOException
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.R
import me.rerere.rikkahub.applyStagedRestoreAtLaunch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The launch's staged-restore pass (AxonApp), driven with every outcome. A restore that rolled back
 * (or failed in a way nobody expected) used to tell him so in hard-coded Chinese, the one message he
 * most needs to read; each outcome now has its own English string resource. And whatever the restore
 * came to, the pre-upgrade copy of the database is kept before the pass returns (Wave 4).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RestoreRolledBackNoticeTest {

    /** What the launch says, and how many times it kept the pre-upgrade copy, for [restore]. */
    private fun launchWith(restore: suspend () -> Boolean): Pair<List<String>, Int> {
        val app = RuntimeEnvironment.getApplication()
        val said = mutableListOf<String>()
        var kept = 0
        runBlocking {
            applyStagedRestoreAtLaunch(restore = restore, toastOnMain = { said += app.getString(it) }, keepPreUpgradeCopy = { kept++ })
        }
        return said to kept
    }

    private fun String.hasHan() = any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }

    @Test
    fun `a rolled-back restore says, in English, that his data was kept`() {
        val (said, kept) = launchWith { throw RestoreFailedException(IOException("disk full")) }

        assertEquals(listOf("Restore failed — your data was kept. Import the backup again."), said)
        assertFalse(said.single(), said.single().hasHan())
        assertEquals(1, kept)
    }

    @Test
    fun `an unexpected failure says the same`() {
        val (said, kept) = launchWith { throw IllegalStateException("boom") }

        assertEquals(listOf(RuntimeEnvironment.getApplication().getString(R.string.backup_restore_rolled_back)), said)
        assertFalse(said.single(), said.single().hasHan())
        assertEquals(1, kept)
    }

    @Test
    fun `every outcome keeps the pre-upgrade copy and says something true`() {
        val app = RuntimeEnvironment.getApplication()
        val outcomes = listOf<Pair<suspend () -> Boolean, List<String>>>(
            Pair({ true }, listOf(app.getString(R.string.backup_page_restore_success))),
            Pair({ false }, emptyList()),
            Pair({ throw RestoreDroppedException() }, listOf(app.getString(R.string.backup_restore_dropped_stale))),
            Pair({ throw RestoreNotAppliedException(IOException("marker")) }, listOf(app.getString(R.string.backup_restore_not_applied))),
        )
        outcomes.forEach { (restore, expected) ->
            val (said, kept) = launchWith(restore)
            assertEquals(expected, said)
            assertEquals("the pre-upgrade copy is kept: $expected", 1, kept)
        }
    }
}

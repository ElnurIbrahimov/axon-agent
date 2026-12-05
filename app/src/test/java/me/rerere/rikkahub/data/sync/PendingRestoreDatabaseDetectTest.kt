package me.rerere.rikkahub.data.sync

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Phase 5.4 pins: only a restore that actually stages a database triggers the
 * post-restore message-index rebuild marker (a settings-only restore must not rebuild).
 */
class PendingRestoreDatabaseDetectTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun restore(): PendingRestore = PendingRestore(
        root = File(tmp.root, "backup-restore"),
        databaseFile = File(tmp.root, "db/rikkahub.db"),
        filesDir = File(tmp.root, "files"),
    )

    @Test
    fun `a staged database is detected`() {
        val r = restore()
        val staging = r.createStagingDirectory()
        val db = File(staging, "payload/database/rikkahub.db")
        db.parentFile!!.mkdirs()
        db.writeText("db")
        r.publish(staging)
        assertTrue(r.hasPendingDatabase())
    }

    @Test
    fun `a settings-only staging is not a database restore`() {
        val r = restore()
        val staging = r.createStagingDirectory()
        File(staging, "settings.json").writeText("{}")
        r.publish(staging)
        assertFalse(r.hasPendingDatabase())
    }
}

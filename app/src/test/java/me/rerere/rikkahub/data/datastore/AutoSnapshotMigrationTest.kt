package me.rerere.rikkahub.data.datastore

import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The weekly copy on this phone: switched on once, on an old install and a new one, then his choice stands. */
class AutoSnapshotMigrationTest {

    @Test
    fun `an install with the weekly copy off gets it switched on once`() {
        val after = Settings(autoSnapshotEnabled = false).withAutoSnapshotOnce()
        assertTrue(after.autoSnapshotEnabled)
        assertTrue(after.autoSnapshotDefaultApplied)
    }

    @Test
    fun `a fresh install reads off and is switched on the same way`() {
        // The stored default stays off (no data-class flip); the marker is what turns it on.
        assertFalse(Settings().autoSnapshotEnabled)
        assertTrue(Settings().withAutoSnapshotOnce().autoSnapshotEnabled)
    }

    @Test
    fun `turning it off afterwards is respected`() {
        val chosen = Settings(autoSnapshotEnabled = false, autoSnapshotDefaultApplied = true)
        assertSame(chosen, chosen.withAutoSnapshotOnce())
        assertFalse(chosen.withAutoSnapshotOnce().autoSnapshotEnabled)
    }

    @Test
    fun `applied with the shrinking marker, each one runs once`() {
        val once = Settings(enableAutoCompaction = false, autoSnapshotEnabled = false).withAutoCompactionOnce().withAutoSnapshotOnce()
        assertTrue(once.enableAutoCompaction && once.autoSnapshotEnabled)
        val chosen = once.copy(enableAutoCompaction = false, autoSnapshotEnabled = false)
        val again = chosen.withAutoCompactionOnce().withAutoSnapshotOnce()
        assertFalse(again.enableAutoCompaction)
        assertFalse(again.autoSnapshotEnabled)
    }
}

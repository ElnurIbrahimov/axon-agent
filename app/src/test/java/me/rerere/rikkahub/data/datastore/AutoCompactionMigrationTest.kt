package me.rerere.rikkahub.data.datastore

import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Long chats shrink automatically: switched on once for an existing install, then the owner's choice stands. */
class AutoCompactionMigrationTest {

    @Test
    fun `an install with shrinking off gets it switched on once`() {
        val after = Settings(enableAutoCompaction = false).withAutoCompactionOnce()
        assertTrue(after.enableAutoCompaction)
        assertTrue(after.autoCompactionDefaultApplied)
    }

    @Test
    fun `turning it off afterwards is respected`() {
        val chosen = Settings(enableAutoCompaction = false, autoCompactionDefaultApplied = true)
        assertSame(chosen, chosen.withAutoCompactionOnce())
        assertFalse(chosen.withAutoCompactionOnce().enableAutoCompaction)
    }

    @Test
    fun `a new install starts with it on`() {
        assertTrue(Settings().enableAutoCompaction)
    }
}

package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R7.6: the background workers ran straight through "Pause automations". */
class AutomationsPausedTest {

    @Test
    fun `a pause until later holds the workers, an ended one does not`() {
        val now = 1_800_000_000_000L
        assertTrue(automationsPaused(Settings(automationsPausedUntilMs = now + 60_000), now))
        assertFalse(automationsPaused(Settings(automationsPausedUntilMs = now - 1), now))
    }
}

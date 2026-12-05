package me.rerere.rikkahub.ui.components.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.rikkahub.data.datastore.BackupReminderConfig
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The sidebar's slim backup-due banner: one line, opens Backup, the X snoozes it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackupReminderBannerTest {

    @get:Rule
    val compose = createComposeRule()

    private val day = 24L * 60 * 60 * 1000

    private fun settings(config: BackupReminderConfig) = Settings(backupReminderConfig = config)

    @Test
    fun `a due backup shows one line that opens backup and can be dismissed`() {
        val events = mutableListOf<String>()
        val due = BackupReminderConfig(enabled = true, intervalDays = 7, lastBackupTime = System.currentTimeMillis() - 10 * day)
        compose.setContent {
            MaterialTheme {
                BackupReminderBanner(settings(due), onClick = { events += "open" }, onDismiss = { events += "dismiss" })
            }
        }

        compose.onNodeWithText("Last backup 10 days ago").performClick()
        compose.onNodeWithContentDescription("Dismiss").performClick()

        assertEquals(listOf("open", "dismiss"), events)
    }

    @Test
    fun `a never-backed-up install says so`() {
        compose.setContent {
            MaterialTheme {
                BackupReminderBanner(settings(BackupReminderConfig(enabled = true)), onClick = {}, onDismiss = {})
            }
        }

        compose.onNodeWithText("Never backed up").assertExists()
    }

    @Test
    fun `the banner shows only when due and not snoozed`() {
        val now = System.currentTimeMillis()
        val due = BackupReminderConfig(enabled = true, intervalDays = 7, lastBackupTime = now - 10 * day)

        assertTrue(isBackupReminderShown(due, now))
        assertFalse(isBackupReminderShown(due.copy(enabled = false), now))
        assertFalse(isBackupReminderShown(due.copy(lastBackupTime = now - 2 * day), now))
        assertFalse(isBackupReminderShown(due.copy(dismissedAt = now - day / 2), now))
        assertTrue(isBackupReminderShown(due.copy(dismissedAt = now - 2 * day), now))
    }
}

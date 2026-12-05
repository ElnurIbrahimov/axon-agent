package me.rerere.rikkahub.ui.pages.setting

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A settings row turns red only when a feature in use cannot work, or a backup goes stale. */
class SettingsHealthTest {

    private val healthy = SettingsHealthFacts(
        termuxToolsOn = true, termuxReady = true,
        screenToolsOn = true, accessibilityOn = true,
        shizukuToolsOn = false, shizukuRunning = false,
        mcpFailed = false,
        safeBackupOn = true, safeBackupError = false, backupDaysAgo = 0,
        jobsOn = true, batteryExempt = true,
    )

    @Test
    fun `a healthy phone shows no alerts, and unused features never do`() {
        assertTrue(settingsAlerts(healthy).isEmpty())
        // Shizuku is off in every assistant: not running is fine.
        assertTrue(settingsAlerts(healthy.copy(shizukuRunning = false)).isEmpty())
        assertTrue(settingsAlerts(healthy.copy(termuxToolsOn = false, termuxReady = false)).isEmpty())
    }

    @Test
    fun `each broken feature in use lights its own row`() {
        assertEquals(setOf(SettingsAlert.Termux), settingsAlerts(healthy.copy(termuxReady = false)))
        assertEquals(setOf(SettingsAlert.Accessibility), settingsAlerts(healthy.copy(accessibilityOn = false)))
        assertEquals(setOf(SettingsAlert.Mcp), settingsAlerts(healthy.copy(mcpFailed = true)))
        assertEquals(setOf(SettingsAlert.Battery), settingsAlerts(healthy.copy(batteryExempt = false)))
        assertEquals(setOf(SettingsAlert.Backup), settingsAlerts(healthy.copy(safeBackupError = true)))
        assertEquals(setOf(SettingsAlert.Backup), settingsAlerts(healthy.copy(backupDaysAgo = BACKUP_ALERT_DAYS)))
        assertEquals(setOf(SettingsAlert.Backup), settingsAlerts(healthy.copy(backupDaysAgo = null)))
        // Safe backup switched off: the owner chose that, no nagging.
        assertTrue(settingsAlerts(healthy.copy(safeBackupOn = false, backupDaysAgo = null)).isEmpty())
    }
}

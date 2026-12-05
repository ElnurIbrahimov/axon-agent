package me.rerere.rikkahub.data.sync

import me.rerere.rikkahub.testsupport.SourcePin
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M53 - continuity smalls: backup health, snapshot rows, first-run card. */
class BackupContinuityTest {

    @Test
    fun `backup health plus snapshot rows plus first-run card are wired`() {
        val importTab = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/backup/tabs/ImportExportTab.kt")
        assertTrue(importTab.contains("backup_health_line"))
        assertTrue(importTab.contains("backup_health_overdue"))
        assertTrue(importTab.contains("backupAgeLabel"))
        assertTrue(importTab.contains("onBrowse"))
        assertTrue(importTab.contains("Screen.BackupBrowser(path = snapshot.absolutePath)"))

        val page = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/backup/BackupPage.kt")
        assertTrue(page.contains("isEmptyInstall"))
        assertTrue(page.contains("backup_first_run_card_title"))
        assertTrue(page.contains("ConversationDAO"))

        val strings = SourcePin.text("app/src/main/res/values/strings.xml")
        assertTrue(strings.contains("backup_health_none"))
        assertTrue(strings.contains("backup_first_run_card_body"))
    }
}

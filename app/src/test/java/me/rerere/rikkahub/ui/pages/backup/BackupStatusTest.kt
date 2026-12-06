package me.rerere.rikkahub.ui.pages.backup

import me.rerere.rikkahub.ui.pages.backup.tabs.BackupFreshness
import me.rerere.rikkahub.ui.pages.backup.tabs.PhoneCopyKind
import me.rerere.rikkahub.ui.pages.backup.tabs.backupCardGood
import me.rerere.rikkahub.ui.pages.backup.tabs.backupFreshness
import me.rerere.rikkahub.ui.pages.backup.tabs.phoneCopyKindOf
import me.rerere.rikkahub.ui.pages.backup.tabs.restoreConfirmName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** The Backup page's status line and copy names, from times and file names. */
class BackupStatusTest {

    private val zone = ZoneId.of("Asia/Baku")
    private fun at(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `the status says never, today, recent or over a week`() {
        val now = at("2026-11-21T22:40:00")
        assertEquals(BackupFreshness.NEVER, backupFreshness(0L, now, zone))
        assertEquals(BackupFreshness.TODAY, backupFreshness(at("2026-11-21T00:05:00"), now, zone))
        assertEquals(BackupFreshness.RECENT, backupFreshness(at("2026-11-20T23:59:00"), now, zone))
        assertEquals(BackupFreshness.RECENT, backupFreshness(at("2026-11-15T22:41:00"), now, zone))
        assertEquals(BackupFreshness.STALE, backupFreshness(at("2026-11-14T22:39:00"), now, zone))
    }

    @Test
    fun `the card shows backed up only for a daily backup that is on, working and fresh`() {
        val now = at("2026-11-21T22:40:00")
        val hour = 60L * 60 * 1000
        assertTrue(backupCardGood(dailyOn = true, dailyError = "", dailyLastSuccessMs = now - hour, nowMs = now))
        assertFalse("daily off", backupCardGood(dailyOn = false, dailyError = "", dailyLastSuccessMs = now - hour, nowMs = now))
        assertFalse("last run failed", backupCardGood(dailyOn = true, dailyError = "Lost access to the backup folder.", dailyLastSuccessMs = now - hour, nowMs = now))
        assertFalse("never ran", backupCardGood(dailyOn = true, dailyError = "", dailyLastSuccessMs = 0L, nowMs = now))
        // Today's three-day clock, not the seven-day line of the title.
        assertFalse("three days without a success", backupCardGood(dailyOn = true, dailyError = "", dailyLastSuccessMs = now - 72 * hour, nowMs = now))
        assertTrue(backupCardGood(dailyOn = true, dailyError = "", dailyLastSuccessMs = now - 71 * hour, nowMs = now))
        // A manual export this morning does not make a stale daily backup look fine: only the
        // daily one's time goes in, whatever the title says about the newest copy of any kind.
        assertEquals(BackupFreshness.TODAY, backupFreshness(at("2026-11-21T09:00:00"), now, zone))
        assertFalse(backupCardGood(dailyOn = true, dailyError = "", dailyLastSuccessMs = at("2026-11-10T03:00:00"), nowMs = now))
    }

    @Test
    fun `a copy is named for what made it, not its file name`() {
        assertEquals(PhoneCopyKind.BEFORE_UPDATE, phoneCopyKindOf("pre_upgrade_20261119_211048_v61.zip"))
        assertEquals(PhoneCopyKind.BEFORE_RESTORE, phoneCopyKindOf("pre_restore_20261119_211048.zip"))
        assertEquals(PhoneCopyKind.WEEKLY, phoneCopyKindOf("auto_20261119_030000.zip"))
    }

    @Test
    fun `the restore confirm names the file he picked, else this backup`() {
        assertEquals("axon_backup_20261201_201000.zip", restoreConfirmName("axon_backup_20261201_201000.zip", "This backup"))
        assertEquals("This backup", restoreConfirmName(null, "This backup"))
        assertEquals("This backup", restoreConfirmName("  ", "This backup"))
    }
}

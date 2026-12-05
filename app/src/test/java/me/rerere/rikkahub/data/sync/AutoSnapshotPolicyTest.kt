package me.rerere.rikkahub.data.sync

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AutoSnapshotPolicyTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `never ran is due, disabled never is`() {
        assertTrue(AutoSnapshotPolicy.isDue(true, 0L, 1_000_000L, 7))
        assertFalse(AutoSnapshotPolicy.isDue(false, 0L, 1_000_000L, 7))
    }

    @Test
    fun `interval gate`() {
        val day = 24L * 60 * 60 * 1000
        val now = 10 * day
        assertFalse(AutoSnapshotPolicy.isDue(true, now - 6 * day, now, 7))
        assertTrue(AutoSnapshotPolicy.isDue(true, now - 7 * day, now, 7))
        assertTrue(AutoSnapshotPolicy.isDue(true, now - 30 * day, now, 7))
        // a garbage interval falls back to at least one day
        assertTrue(AutoSnapshotPolicy.isDue(true, now - 2 * day, now, 0))
    }

    @Test
    fun `schedule delay mirrors the due rules`() {
        val day = 24L * 60 * 60 * 1000
        val now = 10 * day
        assertEquals(null, AutoSnapshotPolicy.scheduleDelayMs(false, now, now, 7))
        assertEquals(0L, AutoSnapshotPolicy.scheduleDelayMs(true, 0L, now, 7))
        assertEquals(2 * day, AutoSnapshotPolicy.scheduleDelayMs(true, now - 5 * day, now, 7))
        assertEquals(0L, AutoSnapshotPolicy.scheduleDelayMs(true, now - 9 * day, now, 7))
        // garbage interval falls back to at least one day, same as isDue
        assertEquals(day, AutoSnapshotPolicy.scheduleDelayMs(true, now, now, 0))
    }

    @Test
    fun `file name carries a sortable timestamp`() {
        val name = AutoSnapshotPolicy.fileName(LocalDateTime.of(2026, 9, 29, 21, 5, 0))
        assertEquals("auto_20260929_210500.zip", name)
    }

    @Test
    fun `pruning keeps the newest N and ignores foreign files`() {
        val files = listOf(
            "auto_20260101_000000.zip",
            "auto_20260102_000000.zip",
            "auto_20260103_000000.zip",
            "auto_20260104_000000.zip",
            "auto_20260105_000000.zip",
            "manual_backup.zip",
        ).map { folder.newFile(it) }
        val deletions = AutoSnapshotPolicy.selectForDeletion(files, keep = 3)
            .map { it.name }
            .sorted()
        assertEquals(
            listOf("auto_20260101_000000.zip", "auto_20260102_000000.zip"),
            deletions,
        )
        // keep floor of 1 protects everything but the newest
        assertEquals(
            listOf(
                "auto_20260101_000000.zip",
                "auto_20260102_000000.zip",
                "auto_20260103_000000.zip",
                "auto_20260104_000000.zip",
            ),
            AutoSnapshotPolicy.selectForDeletion(files, keep = 0).map { it.name }.sorted(),
        )
    }
}

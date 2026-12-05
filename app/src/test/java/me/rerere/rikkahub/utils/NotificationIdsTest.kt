package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationIdsTest {

    @Test
    fun `fixed ids never clash with each other or the budget-alert range`() {
        // The memory reminder and the backup-shrank warning shared 742_002, so either could
        // replace the other; the trigger-filter notice sat inside the budget-alert range.
        assertEquals(NotificationIds.FIXED.size, NotificationIds.FIXED.toSet().size)
        for (id in NotificationIds.FIXED) {
            assertTrue("$id is inside the budget-alert range", id !in NotificationIds.BUDGET_ALERT_RANGE)
            assertTrue("$id is inside the background-run range", id !in NotificationIds.BACKGROUND_RUN_RANGE)
        }
        // R7.13: two background runs at once had one notice between them.
        val a = NotificationIds.backgroundRun(java.util.UUID.fromString("00000000-0000-0000-0000-000000000001"))
        val b = NotificationIds.backgroundRun(java.util.UUID.fromString("00000000-0000-0000-0000-000000000002"))
        assertTrue(a != b && a in NotificationIds.BACKGROUND_RUN_RANGE && b in NotificationIds.BACKGROUND_RUN_RANGE)
        assertTrue(me.rerere.rikkahub.service.MemoryDreamWorker.NOTIFICATION_ID != me.rerere.rikkahub.service.SafeBackupWorker.SHRANK_NOTIFICATION_ID)
    }
}

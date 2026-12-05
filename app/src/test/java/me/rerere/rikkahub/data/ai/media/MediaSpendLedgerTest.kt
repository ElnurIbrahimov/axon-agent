package me.rerere.rikkahub.data.ai.media

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ten-lens 2026-10-11 L10-05 - paid-media call accounting: per-conversation counts that
 * ride `check_token_usage` and the budget-alert notification (token budgets cannot see
 * media spend).
 */
class MediaSpendLedgerTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `records, merges and snapshots per conversation`() {
        MediaSpendLedger.record("conv-a", "image", 2)
        MediaSpendLedger.record("conv-a", "image")
        MediaSpendLedger.record("conv-a", "video")
        MediaSpendLedger.record("conv-b", "edit", 3)
        try {
            assertEquals(mapOf("image" to 3, "video" to 1), MediaSpendLedger.snapshot("conv-a"))
            assertEquals(4, MediaSpendLedger.totalCalls("conv-a"))
            assertEquals(mapOf("edit" to 3), MediaSpendLedger.snapshot("conv-b"))
        } finally {
            MediaSpendLedger.clear("conv-a")
            MediaSpendLedger.clear("conv-b")
        }
    }

    @Test
    fun `null ids and non-positive counts are ignored`() {
        MediaSpendLedger.record(null, "image")
        MediaSpendLedger.record("", "image")
        MediaSpendLedger.record("conv-x", "image", 0)
        assertEquals(emptyMap<String, Int>(), MediaSpendLedger.snapshot("conv-x"))
        assertEquals(0, MediaSpendLedger.totalCalls(null))
    }

    @Test
    fun `clear removes the conversation entry`() {
        MediaSpendLedger.record("conv-c", "video")
        assertEquals(1, MediaSpendLedger.totalCalls("conv-c"))
        MediaSpendLedger.clear("conv-c")
        assertEquals(0, MediaSpendLedger.totalCalls("conv-c"))
    }

    @Test
    fun `ledger rides check_token_usage, the budget alert and delete`() {
        val cost = repoFile("app/src/main/java/me/rerere/rikkahub/costguards/CostGuardTools.kt").readText().replace("\r\n", "\n")
        assertTrue(cost.contains("MediaSpendLedger.snapshot("))
        assertTrue(cost.contains("put(\"media_calls\""))
        val service = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        // dig 01 F9.4 - the budget alert moved to ChatNotificationController.
        val notifications = repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatNotificationController.kt").readText().replace("\r\n", "\n")
        assertTrue(notifications.contains("MediaSpendLedger\n                .totalCalls("))
        assertTrue(notifications.contains("budget_alert_media_calls"))
        assertTrue(service.contains("MediaSpendLedger.clear(conversation.id.toString())"))
        val local = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/LocalTools.kt").readText().replace("\r\n", "\n")
        assertEquals(
            "all four media tools (image, edit, video, music) must record against the calling conversation",
            4,
            Regex("callerConversationId = invocationContext.callerConversationId").findAll(local).count(),
        )
    }
}

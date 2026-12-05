package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Companion reach-out round - inline reply from the success notification. Pure-function
 * coverage for the reply text sanitizer plus source pins for the fragile parts (the
 * FLAG_MUTABLE requirement, manifest registration, deleted-conversation guard).
 */
class CronReplyReceiverTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `blank replies are ignored`() {
        assertNull(sanitizeReplyText(null))
        assertNull(sanitizeReplyText(""))
        assertNull(sanitizeReplyText("   \n  "))
    }

    @Test
    fun `replies are trimmed`() {
        assertEquals("hello", sanitizeReplyText("  hello  "))
    }

    @Test
    fun `long replies are capped`() {
        val capped = sanitizeReplyText("y".repeat(5_000))!!
        assertEquals(4_000, capped.length)
    }

    @Test
    fun `receiver is registered, mutable, and guards against deleted conversations`() {
        val manifest = repoFile("app/src/main/AndroidManifest.xml").readText().replace("\r\n", "\n")
        assertTrue(manifest.contains("android:name=\".service.CronReplyReceiver\""))

        val receiver = repoFile("app/src/main/java/me/rerere/rikkahub/service/CronReplyReceiver.kt").readText().replace("\r\n", "\n")
        assertTrue(receiver.contains("RemoteInput.getResultsFromIntent(intent)"))
        assertTrue(receiver.contains("existsConversationById(conversationId)"))
        assertTrue(receiver.contains("chatService.sendMessage(conversationId, listOf(UIMessagePart.Text(text)), ownerTyped = true)"))

        // Ten-lens 2026-10-11 L8-07 - validate BEFORE cancelling the chip: an unparseable
        // intent must not clear the notification and then drop the reply.
        val sanitizeAt = receiver.indexOf("sanitizeReplyText(")
        val cancelAt = receiver.indexOf(
            "context.cancelNotification(intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0))",
        )
        assertTrue(sanitizeAt in 1 until cancelAt)
        // deep-10 C30 - jobId.hashCode() is negative roughly half the time, so the chip
        // cancel rides hasExtra presence (any int id), not a >= 0 sentinel test.
        assertTrue(receiver.contains("intent.hasExtra(EXTRA_NOTIFICATION_ID)"))

        val worker = repoFile("app/src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt").readText().replace("\r\n", "\n")
        // FLAG_MUTABLE is load-bearing: with an immutable PendingIntent the system cannot
        // attach the typed reply text to the intent.
        assertTrue(worker.contains("PendingIntent.FLAG_MUTABLE"))
        assertTrue(worker.contains("RemoteInput.Builder(CronReplyReceiver.KEY_REPLY_TEXT)"))
        assertTrue(worker.contains("CronReplyReceiver.EXTRA_NOTIFICATION_ID"))
    }
}

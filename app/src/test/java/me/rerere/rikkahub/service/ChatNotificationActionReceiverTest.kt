package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * improve-10 M31 - chat notification actions: receiver discipline (validate-first,
 * deleted-conversation guard), the controller's action wiring, and the stop-path cleanup.
 */
class ChatNotificationActionReceiverTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `receiver is registered and disciplined`() {
        val manifest = repoFile("app/src/main/AndroidManifest.xml").readText().replace("\r\n", "\n")
        assertTrue(manifest.contains("android:name=\".service.ChatNotificationActionReceiver\""))

        val receiver = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatNotificationActionReceiver.kt").readText().replace("\r\n", "\n")
        assertTrue(receiver.contains("ACTION_CHAT_REPLY"))
        assertTrue(receiver.contains("ACTION_CHAT_STOP"))
        assertTrue(receiver.contains("RemoteInput.getResultsFromIntent(intent)"))
        assertTrue(receiver.contains("existsConversationById(conversationId)"))
        assertTrue(receiver.contains("chatService.sendMessage(conversationId, listOf(UIMessagePart.Text(text)), ownerTyped = true)"))
        assertTrue(receiver.contains("chatService.stopGeneration(conversationId)"))

        // Validate BEFORE cancelling the chip (same shape CronReplyReceiver pins).
        val sanitizeAt = receiver.indexOf("sanitizeReplyText(")
        val cancelAt = receiver.indexOf("context.cancelNotification(intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0))")
        assertTrue(sanitizeAt in 1 until cancelAt)
    }

    @Test
    fun `controller wires reply and stop actions`() {
        val controller = repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatNotificationController.kt").readText().replace("\r\n", "\n")
        assertTrue(controller.contains("actions = listOf(chatReplyAction(conversationId))"))
        assertTrue(controller.contains("actions = listOf(chatStopAction(conversationId))"))
        // FLAG_MUTABLE is required for RemoteInput results.
        assertTrue(controller.contains("PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE"))
        // Distinct request-code spaces for the two broadcast actions.
        assertTrue(controller.contains("+ 2_000_000"))
        assertTrue(controller.contains("+ 3_000_000"))
    }

    @Test
    fun `automation and approval actions are disciplined`() {
        val receiver = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatNotificationActionReceiver.kt").readText().replace("\r\n", "\n")
        // Approval: unlock-gated, once-only.
        assertTrue(receiver.contains("ACTION_TOOL_APPROVE"))
        assertTrue(receiver.contains("isKeyguardLocked"))
        assertTrue(receiver.contains("ApprovalScope.Once"))
        // Automation: retry re-fires; pause disables + cancels.
        assertTrue(receiver.contains("ACTION_CRON_RETRY"))
        assertTrue(receiver.contains("cronScheduler.triggerNow(jobId)"))
        assertTrue(receiver.contains("job.copy(enabled = false)"))
        // Commitments: done closes; snooze defers.
        assertTrue(receiver.contains("ACTION_COMMITMENT_DONE"))
        assertTrue(receiver.contains("CommitmentStatus.DONE"))
        assertTrue(receiver.contains("commitmentStore.snooze("))

        val controller = repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatNotificationController.kt").readText().replace("\r\n", "\n")
        assertTrue(controller.contains("ToolApprovalDefaults.NO_ALWAYS_ALLOW"))
        assertTrue(controller.contains("toolDecisionAction("))

        val cron = repoFile("app/src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt").readText().replace("\r\n", "\n")
        assertTrue(cron.contains("notif_action_retry"))
        assertTrue(cron.contains("notif_action_pause"))
        val nudge = repoFile("app/src/main/java/me/rerere/rikkahub/service/CommitmentNudgeWorker.kt").readText().replace("\r\n", "\n")
        assertTrue(nudge.contains("notif_action_done"))
        assertTrue(nudge.contains("notif_action_snooze"))
    }

    @Test
    fun `stop clears the live update everywhere`() {
        val service = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        assertTrue(service.contains("notifications.cancelLiveUpdateNotification(conversationId)"))
    }
}

package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Companion reach-out round - source pins for the success-notification wiring: the worker
 * call site is gated by the setting and reads its preview from the finished conversation;
 * the notification DSL gained an append-only `actions` field (the reply input ships on
 * top of it). Behavioral coverage for the preview fn lives in [CompletionSnippetTest].
 */
class SuccessNotificationWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `worker posts a gated success notification with a preview and a deep link`() {
        val worker = repoFile("app/src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt").readText().replace("\r\n", "\n")
        // deep-10 C02 - the gate reads the load-guarded settingsFlowRaw: the placeholder
        // settingsFlow would fail open on a cold-start cron run.
        assertTrue(
            worker.contains(
                // improve-10 M36 - the condition reads the parked-aware final outcome.
                "if (finalOutcome == \"success\" && job.mode == \"llm\" && " +
                    "settingsStore.settingsFlowRaw.first().cronNotifyOnSuccess)",
            ),
        )
        assertTrue(worker.contains("postSuccessNotification(job, convIdMaybe?.toString(), snippet, hideOnLock)"))
        assertTrue(worker.contains("chatService.conversationPendingIntent(id)"))
        assertTrue(worker.contains(".let(::completionSnippet)"))

        val chat = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        assertTrue(chat.contains("fun conversationPendingIntent(conversationId: Uuid): PendingIntent"))
    }

    @Test
    fun `notification dsl carries actions without changing existing callers`() {
        val util = repoFile("app/src/main/java/me/rerere/rikkahub/utils/NotificationUtil.kt").readText().replace("\r\n", "\n")
        assertTrue(util.contains("var actions: List<NotificationCompat.Action> = emptyList()"))
        assertTrue(util.contains("config.actions.forEach { addAction(it) }"))
    }
}

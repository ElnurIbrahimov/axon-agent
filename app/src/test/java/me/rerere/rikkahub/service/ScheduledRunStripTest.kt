package me.rerere.rikkahub.service

import java.io.File
import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.brief.DailyBriefJob
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Brief round - scheduled-run display strips: the Daily brief writes every morning into one
 * chat (each prompt turn cut to a dated line, never dropped), and the `[System]` delivery
 * directive must never show in any chat (removed in place for ordinary jobs).
 * Pure helpers here; the worker/service call sites are source-scanned.
 */
class ScheduledRunStripTest {

    private fun msg(role: MessageRole, text: String) =
        UIMessage(role = role, parts = listOf(UIMessagePart.Text(text)))

    private fun conversation(vararg nodes: MessageNode) =
        Conversation(assistantId = Uuid.random(), messageNodes = nodes.toList())

    private fun firstText(conv: Conversation): String =
        (conv.messageNodes.first().currentMessage.parts.first() as UIMessagePart.Text).text

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `daily brief jobs are recognized by stable id or tag`() {
        val byId = DailyBriefJob.build("a1", 8, 0, null, 0L, "Daily brief")
        assertTrue(isDailyBriefJob(byId))
        assertTrue(isDailyBriefJob(byId.copy(id = "custom", tags = "morning, brief")))
        assertFalse(isDailyBriefJob(byId.copy(id = "custom", tags = null)))
        assertFalse(isDailyBriefJob(byId.copy(id = "custom", tags = "companion")))
    }

    @Test
    fun `cron directive is removed from the first user turn in place`() {
        val conv = conversation(
            MessageNode.of(msg(MessageRole.USER, CRON_DELIVERY_DIRECTIVE + "\n\nSummarize my notes")),
            MessageNode.of(msg(MessageRole.ASSISTANT, "Here is the summary")),
        )
        val stripped = stripCronDirectiveFromConversation(conv)
        assertEquals(2, stripped.messageNodes.size)
        assertEquals("Summarize my notes", firstText(stripped))
        assertEquals("Here is the summary", (stripped.messageNodes[1].currentMessage.parts.first() as UIMessagePart.Text).text)
        // Idempotent: nothing left to strip, the same instance comes back.
        assertTrue(stripped === stripCronDirectiveFromConversation(stripped))
    }

    @Test
    fun `conversations without the directive are left untouched`() {
        val conv = conversation(
            MessageNode.of(msg(MessageRole.USER, "plain task text")),
            MessageNode.of(msg(MessageRole.ASSISTANT, "ok")),
        )
        assertTrue(conv === stripCronDirectiveFromConversation(conv))
    }

    @Test
    fun `worker routes the three strip shapes through ChatService`() {
        val worker = repoFile("app/src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt").readText().replace("\r\n", "\n")
        assertTrue(worker.contains("isDailyBriefJob(job) ->"))
        assertTrue(worker.contains("chatService.stripDailyBriefPrompt(convId, title = job.name)"))
        assertTrue(worker.contains("chatService.stripCronDeliveryDirective(convId)"))
        // 2026-10-29 - the companion check-in is gone; a resurrected call would be a regression.
        assertFalse(worker.contains("stripCompanionCheckInPrompt"))

        val service = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        assertTrue(service.contains("suspend fun stripDailyBriefPrompt(conversationId: Uuid, title: String)"))
        assertTrue(service.contains("suspend fun stripCronDeliveryDirective(conversationId: Uuid)"))
    }

    @Test
    fun `brief prompts are cut to a dated line and the briefs stay apart`() {
        val prompt = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text(CRON_DELIVERY_DIRECTIVE + "\n\nCompose the brief")),
            appOrigin = AppOrigin.SCHEDULED_JOB,
        )
        // Yesterday's chat (its prompt already gone or cut), today's run appended under it.
        val conv = conversation(
            MessageNode.of(msg(MessageRole.ASSISTANT, "Monday brief")),
            MessageNode.of(msg(MessageRole.USER, "what about lunch?")),
            MessageNode.of(msg(MessageRole.ASSISTANT, "Lunch is at 1")),
            MessageNode.of(prompt),
            MessageNode.of(msg(MessageRole.ASSISTANT, "Tuesday brief")),
        ).copy(title = "[Scheduled] Daily brief")
        val label = briefRequestLabel(java.time.LocalDate.of(2026, 11, 24))
        assertEquals("(Daily brief for Tuesday, November 24)", label)

        val cut = compactBriefPrompts(conv, label, "Daily brief")
        assertEquals("Daily brief", cut.title)
        assertEquals(5, cut.messageNodes.size)
        val cutPrompt = cut.messageNodes[3].currentMessage
        assertEquals(MessageRole.USER, cutPrompt.role)
        assertEquals(label, cutPrompt.toText())
        assertEquals(AppOrigin.SCHEDULED_JOB, cutPrompt.appOrigin)
        // The owner's own turn and every reply are untouched.
        assertEquals("what about lunch?", cut.messageNodes[1].currentMessage.toText())
        assertEquals("Tuesday brief", cut.messageNodes[4].currentMessage.toText())
        // Nothing left to cut: the same instance comes back.
        assertTrue(cut === compactBriefPrompts(cut, label, "Daily brief"))
    }

    @Test
    fun `the brief reuses its last chat`() {
        val worker = repoFile("app/src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt").readText().replace("\r\n", "\n")
        assertTrue(worker.contains("val briefChat = if (resume == null && isDailyBriefJob(job)) briefChatToReuse(job, assistantUuid) else null"))
        assertTrue(worker.contains("} else if (briefChat != null) {\n            Conversation.ofId(id = briefChat, assistantId = assistantUuid)"))
        assertTrue(worker.contains("val reusable = briefChatReusable(conv, chatService.queueState(id))"))
        assertTrue(worker.contains("id.takeIf { reusable && conv.assistantId == assistantId && it !in chatService.generatingConversationIds() }"))
    }
}

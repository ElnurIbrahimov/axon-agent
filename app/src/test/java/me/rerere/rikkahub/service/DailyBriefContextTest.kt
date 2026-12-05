package me.rerere.rikkahub.service

import java.time.LocalDate
import kotlin.uuid.Uuid
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ContextCompactionView
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.chat.automaticCompactionPlan
import me.rerere.rikkahub.service.chat.overCompactionTriggerAtTurnStart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Daily brief writes every morning into one chat. The model must see each brief as a fresh
 * request: only the messages from the newest brief turn onward, never the earlier days.
 */
class DailyBriefContextTest {

    private fun brief(text: String = "[System] ... Compose today's brief") =
        UIMessage.user(text).copy(appOrigin = AppOrigin.DAILY_BRIEF)

    /** A brief turn written before DAILY_BRIEF existed: a scheduled-job turn cut to its dated label. */
    private fun legacyBrief(day: String) =
        UIMessage.user("(Daily brief for $day)").copy(appOrigin = AppOrigin.SCHEDULED_JOB)

    private fun summary() =
        UIMessage.user(ContextCompactionView.SUMMARY_HEADER + "Earlier: the brief searched rates.").copy(isSynthetic = true)

    @Test
    fun `a chat without brief turns is sent as it is`() {
        val chat = listOf(
            UIMessage.user("hi"),
            UIMessage.assistant("hello"),
            UIMessage.user("[System] other job").copy(appOrigin = AppOrigin.SCHEDULED_JOB),
            UIMessage.assistant("done"),
        )
        assertSame(chat, chat.fromLastDailyBrief())
    }

    @Test
    fun `with several briefs the model sees only the newest one onward`() {
        val today = brief()
        val chat = listOf(
            brief(), UIMessage.assistant("Monday brief"),
            brief(), UIMessage.assistant("Tuesday brief"),
            today,
        )
        assertEquals(listOf(today), chat.fromLastDailyBrief())
    }

    @Test
    fun `an old brief turn cut to its dated label is a boundary too`() {
        val chat = listOf(
            legacyBrief("Monday, November 23"), UIMessage.assistant("Monday brief"),
            legacyBrief("Tuesday, November 24"), UIMessage.assistant("Tuesday brief"),
        )
        assertEquals(chat.drop(2), chat.fromLastDailyBrief())
        // A scheduled job's own task text is not a brief label.
        assertFalse(UIMessage.user("Check the server").copy(appOrigin = AppOrigin.SCHEDULED_JOB).isDailyBriefTurn())
        // The owner typing the label himself is not an app turn.
        assertFalse(UIMessage.user("(Daily brief for Monday, November 23)").isDailyBriefTurn())
    }

    @Test
    fun `the owner's replies after the newest brief continue from it`() {
        val chat = listOf(
            legacyBrief("Tuesday, November 24"), UIMessage.assistant("Tuesday brief"),
            brief(), UIMessage.assistant("Wednesday brief"),
            UIMessage.user("more on the rates?"), UIMessage.assistant("Rates held."),
            UIMessage.user("and oil?"),
        )
        assertEquals(chat.drop(2), chat.fromLastDailyBrief())
    }

    @Test
    fun `a compaction summary before the newest brief is dropped with the old days`() {
        val chat = listOf(summary(), UIMessage.assistant("Monday brief"), brief(), UIMessage.assistant("Tuesday"))
        assertEquals(chat.drop(2), chat.fromLastDailyBrief())
    }

    @Test
    fun `a brief folded into the summary and put back keeps the summary`() {
        // ContextCompactionView re-attaches the request right after the summary when the
        // compaction folded it in mid-run: the summary then holds this run's own work.
        val chat = listOf(summary(), brief(), UIMessage.assistant("half the brief"))
        assertSame(chat, chat.fromLastDailyBrief())
    }

    @Test
    fun `the delivered brief is the reply under the newest brief turn, not a later answer`() {
        val chat = listOf(
            brief(), UIMessage.assistant("Tuesday brief"),
            UIMessage.user("more on the rates?"), UIMessage.assistant("Rates held."),
        )
        assertEquals("Tuesday brief", deliveredReply(chat)?.toText())
        // Any other chat: its last answer, as before.
        val job = listOf(UIMessage.user("task"), UIMessage.assistant("first"), UIMessage.assistant("last"))
        assertEquals("last", deliveredReply(job)?.toText())
    }

    @Test
    fun `on a retry day the note quotes the run that succeeded, not the failed try after it`() {
        val utc = TimeZone.UTC
        fun at(day: Int, hour: Int, minute: Int) = LocalDateTime(2026, 11, day, hour, minute)
        val chat = listOf(
            brief().copy(createdAt = at(24, 8, 0)),
            UIMessage.assistant("Tuesday brief").copy(createdAt = at(24, 8, 1)),
            UIMessage.user("more on the rates?").copy(createdAt = at(24, 9, 0)),
            UIMessage.assistant("Rates held.").copy(createdAt = at(24, 9, 1)),
            // Wednesday 08:00 failed, the 09:45 retry was cut off: both sit under Tuesday's run.
            brief().copy(createdAt = at(25, 8, 0)),
            UIMessage.assistant("").copy(createdAt = at(25, 8, 0)),
            brief().copy(createdAt = at(25, 9, 45)),
            UIMessage.assistant("Wednesday: rates").copy(createdAt = at(25, 9, 46)),
        )
        val tuesdayRunFinished = at(24, 8, 5).toInstant(utc).toEpochMilliseconds()
        assertEquals("Tuesday brief", deliveredReply(chat, deliveredAtMs = tuesdayRunFinished, zone = utc)?.toText())
    }

    private fun steps(vararg names: String) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = names.map { UIMessagePart.Tool(toolCallId = it, toolName = "web_search", input = "{}") },
    )

    private val oldDays = listOf(
        legacyBrief("Monday, November 23"), UIMessage.assistant("Monday brief"),
        UIMessage.user("more on the rates?"), UIMessage.assistant("Rates held."),
    )

    @Test
    fun `a long brief run in the reused chat folds its own older steps, never the old days`() {
        val today = brief()
        val chat = oldDays + today + steps("1", "2") + steps("3", "4") + steps("5", "6")
        // Mid-run (keep the last 2 tool calls), with the old days still raw and nothing compacted
        // yet: the planner starts at today's turn, so the run's older steps fold.
        val midRun = automaticCompactionPlan(chat, storedSummary = null, rawTailStartIndex = 0, keepRecentToolCalls = 2, maxTailTokens = null)
        assertEquals(7, midRun.tailStartIndex)
        assertEquals(chat.subList(4, 7), midRun.source)
        // The provider's context-limit retry and the "full active context" pass (keep 0): the whole run.
        val entire = automaticCompactionPlan(chat, storedSummary = null, rawTailStartIndex = 0, keepRecentToolCalls = 0, maxTailTokens = null)
        assertEquals(chat.size, entire.tailStartIndex)
        assertEquals(chat.subList(4, chat.size), entire.source)
        assertTrue(listOf(midRun, entire).all { plan -> plan.source.none { it in oldDays } })
        // An older summary whose tail starts at today's turn is not carried into the run's summary.
        val carried = automaticCompactionPlan(chat, storedSummary = summary(), rawTailStartIndex = 4, keepRecentToolCalls = 0, maxTailTokens = null)
        assertEquals(chat.subList(4, chat.size), carried.source)
    }

    @Test
    fun `a single-message brief run folds across the two passes`() {
        val today = brief()
        val run = steps("1", "2", "3", "4")
        val chat = oldDays + today + run
        // First pass keeps the run's last tool calls, so only the request folds.
        val first = automaticCompactionPlan(chat, storedSummary = null, rawTailStartIndex = 0, keepRecentToolCalls = 2, maxTailTokens = null)
        assertEquals(listOf(today), first.source)
        // Its view is [summary, today's turn put back, run]; the wire keeps that summary (it is today's).
        val summaryOfToday = summary()
        assertEquals(listOf(summaryOfToday, today, run), listOf(summaryOfToday, today, run).fromLastDailyBrief())
        // The keep-0 pass then folds the run itself, on top of today's summary.
        val second = automaticCompactionPlan(chat, storedSummary = summaryOfToday, rawTailStartIndex = 5, keepRecentToolCalls = 0, maxTailTokens = null)
        assertEquals(chat.size, second.tailStartIndex)
        assertEquals(listOf(summaryOfToday, run), second.source)
    }

    @Test
    fun `compaction elsewhere plans as before`() {
        val chat = listOf(UIMessage.user("q1"), UIMessage.assistant("a1"), UIMessage.user("q2"), UIMessage.assistant("a2"))
        val stored = summary()
        val fresh = automaticCompactionPlan(chat, storedSummary = null, rawTailStartIndex = 0, keepRecentToolCalls = 0, maxTailTokens = null)
        assertEquals(2, fresh.tailStartIndex)
        assertEquals(chat.take(2), fresh.source)
        val onTop = automaticCompactionPlan(chat, storedSummary = stored, rawTailStartIndex = 1, keepRecentToolCalls = 0, maxTailTokens = null)
        assertEquals(listOf(stored) + chat.subList(1, 2), onTop.source)
        // A brief already folded into the stored summary: carried on as before.
        val folded = listOf(brief(), UIMessage.assistant("brief"), UIMessage.user("q"), UIMessage.assistant("a"))
        val after = automaticCompactionPlan(folded, storedSummary = stored, rawTailStartIndex = 2, keepRecentToolCalls = 0, maxTailTokens = null)
        assertEquals(listOf(stored) + folded.subList(2, 4), after.source)
    }

    @Test
    fun `turn-start compaction measures what the brief will send, not the old days`() {
        // Yesterday's reply in the shared chat reported a 175K prompt; today's brief sends only
        // its own turn, so it must not compact (summarize every earlier day) before it starts.
        val heavy = UIMessage.assistant("Tuesday brief")
            .copy(usage = TokenUsage(promptTokens = 175_000, completionTokens = 2_000, totalTokens = 177_000))
        val chat = listOf(brief(), heavy, brief())
        assertFalse(overCompactionTriggerAtTurnStart(chat, triggerTokens = 100_000, compactedAtMs = null))
        // An ordinary chat with the same usage still compacts at turn start.
        val plain = listOf(UIMessage.user("q"), heavy, UIMessage.user("next"))
        assertTrue(overCompactionTriggerAtTurnStart(plain, triggerTokens = 100_000, compactedAtMs = null))
    }

    @Test
    fun `a brief run carries its last delivery and its own origin`() {
        val note = previousDeliveryNote("Tuesday brief", 0L)
        val run = cronRunMessage(prompt = "Compose the brief", previousDelivery = note, dailyBrief = true, resumeText = null)
        assertTrue(run.text.startsWith(CRON_DELIVERY_DIRECTIVE))
        assertTrue(run.text.contains(note!!))
        assertTrue(run.text.endsWith("Compose the brief"))
        assertEquals(AppOrigin.DAILY_BRIEF, run.appOrigin)
    }

    @Test
    fun `after the run the brief turn is still cut to its dated label and stays a boundary`() {
        val run = cronRunMessage(prompt = "Compose", previousDelivery = previousDeliveryNote("Tuesday brief", 0L), dailyBrief = true, resumeText = null)
        val turn = UIMessage.user(run.text).copy(appOrigin = run.appOrigin)
        val conv = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(MessageNode.of(turn), MessageNode.of(UIMessage.assistant("Wednesday brief"))),
        )
        val label = briefRequestLabel(LocalDate.of(2026, 11, 25))
        val cut = compactBriefPrompts(conv, label, "Daily brief").messageNodes.first().currentMessage
        assertEquals("(Daily brief for Wednesday, November 25)", cut.toText())
        assertEquals(AppOrigin.DAILY_BRIEF, cut.appOrigin)
        assertTrue(cut.isDailyBriefTurn())
    }

    @Test
    fun `a resumed brief stays inside its run and other jobs keep the scheduled origin`() {
        // The approval resume continues the parked half: tagged as a brief it would cut that half off.
        val resumed = cronRunMessage(prompt = "Compose", previousDelivery = null, dailyBrief = true, resumeText = "[Approval granted] go on")
        assertEquals(AppOrigin.SCHEDULED_JOB, resumed.appOrigin)
        assertEquals(CRON_DELIVERY_DIRECTIVE + "\n\n[Approval granted] go on", resumed.text)
        val job = cronRunMessage(prompt = "Check the server", previousDelivery = null, dailyBrief = false, resumeText = null)
        assertEquals(AppOrigin.SCHEDULED_JOB, job.appOrigin)
        assertEquals(CRON_DELIVERY_DIRECTIVE + "\n\nCheck the server", job.text)
    }
}

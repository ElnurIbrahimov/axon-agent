package me.rerere.rikkahub.data.ai

import android.app.Application
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.service.AppOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The Daily brief's one shared chat: each run's request starts at its own brief turn. The cut is
 * made on the copy sent to the model; the conversation the loop hands back keeps every day.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DailyBriefWireTest {

    private val context get() = RuntimeEnvironment.getApplication()

    private val monday = UIMessage.user("(Daily brief for Monday, November 23)").copy(appOrigin = AppOrigin.SCHEDULED_JOB)
    private val mondayBrief = UIMessage.assistant("Monday brief: rates held")
    private val question = UIMessage.user("what about lunch?")
    private val answer = UIMessage.assistant("Lunch is at 1")
    private val today = UIMessage.user("[System] deliver here\n\nCompose today's brief").copy(appOrigin = AppOrigin.DAILY_BRIEF)

    private fun sentTurns(harness: GenerationLoopHarness) =
        harness.provider.requests.single().filter { it.role != MessageRole.SYSTEM }

    @Test
    fun `a brief run sends only its own turn, the stored chat keeps every day`() = runBlocking {
        val harness = GenerationLoopHarness(context, listOf(GenerationLoopHarness.text("Wednesday brief")))
        val stored = listOf(monday, mondayBrief, question, answer, today)

        val result = harness.run(stored, emptyList())

        val sent = sentTurns(harness)
        assertEquals(listOf(today.id), sent.map { it.id })
        assertTrue(sent.single().toText().contains("Compose today's brief"))
        // Nothing of the earlier days reached the model.
        assertTrue(sent.none { it.toText().contains("Monday brief") || it.toText().contains("Lunch is at 1") })
        // The loop's own list (what ChatService stores) is untouched and gains the reply.
        assertEquals(stored.map { it.id }, result.dropLast(1).map { it.id })
        assertEquals("Wednesday brief", result.last().toText())
    }

    @Test
    fun `the owner's follow-up after a brief continues from that brief`() = runBlocking {
        val harness = GenerationLoopHarness(context, listOf(GenerationLoopHarness.text("Oil rose.")))
        val brief = UIMessage.assistant("Wednesday brief")
        val followUp = UIMessage.user("and oil?")

        harness.run(listOf(monday, mondayBrief, today, brief, followUp), emptyList())

        assertEquals(listOf(today.id, brief.id, followUp.id), sentTurns(harness).map { it.id })
    }

    @Test
    fun `continuing a cut-off brief keeps the cut`() = runBlocking {
        val harness = GenerationLoopHarness(context, listOf(GenerationLoopHarness.text(" and oil rose.")))
        val partial = UIMessage.assistant("Rates held")

        harness.run(listOf(monday, mondayBrief, today, partial), emptyList(), continueReply = true)

        val sent = sentTurns(harness)
        assertEquals(listOf(today.id, partial.id), sent.take(2).map { it.id })
        assertTrue(sent.none { it.id == monday.id || it.id == mondayBrief.id })
    }
}

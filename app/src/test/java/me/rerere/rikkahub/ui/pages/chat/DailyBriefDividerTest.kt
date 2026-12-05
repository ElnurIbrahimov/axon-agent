package me.rerere.rikkahub.ui.pages.chat

import java.time.LocalDate
import java.util.Locale
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.AppOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Each Daily brief in its one shared chat opens with "Daily brief · <day>" instead of its hidden turn. */
class DailyBriefDividerTest {

    private fun node(message: UIMessage) = MessageNode(messages = listOf(message))

    private val wednesday = LocalDate.of(2026, 11, 25)

    @Test
    fun `the divider names the brief and its day`() {
        assertEquals("Daily brief · Wednesday, November 25", dailyBriefDividerLabel("Daily brief", wednesday, Locale.ENGLISH))
        assertEquals("每日简报 · 11月25日 星期三", dailyBriefDividerLabel("每日简报", wednesday, Locale.SIMPLIFIED_CHINESE))
    }

    @Test
    fun `each brief's reply carries its own turn, the turn itself stays out of the rows`() {
        val legacy = node(UIMessage.user("(Daily brief for Tuesday, November 24)").copy(appOrigin = AppOrigin.SCHEDULED_JOB))
        val tuesday = node(UIMessage.assistant("Tuesday brief"))
        val question = node(UIMessage.user("more on rates?"))
        val answer = node(UIMessage.assistant("Rates held."))
        val today = node(UIMessage.user("[System] ... Compose").copy(appOrigin = AppOrigin.DAILY_BRIEF))
        val wednesdayBrief = node(UIMessage.assistant("Wednesday brief"))
        val nodes = listOf(legacy, tuesday, question, answer, today, wednesdayBrief)

        val groups = nodes.visibleInChat().groupAutomaticCompactionMessages()
        assertEquals(listOf(tuesday.id, question.id, answer.id, wednesdayBrief.id), groups.map { it.id })
        assertEquals(
            listOf(legacy.currentMessage, null, null, today.currentMessage),
            nodes.dailyBriefTurnsBefore(groups),
        )
    }

    @Test
    fun `a brief still waiting for its reply shows no divider yet, and other jobs never do`() {
        val job = node(UIMessage.user("[System] Check the server").copy(appOrigin = AppOrigin.SCHEDULED_JOB))
        val jobReply = node(UIMessage.assistant("Server is up"))
        val pending = node(UIMessage.user("[System] ... Compose").copy(appOrigin = AppOrigin.DAILY_BRIEF))
        val nodes = listOf(job, jobReply, pending)

        val groups = nodes.visibleInChat().groupAutomaticCompactionMessages()
        assertTrue(nodes.dailyBriefTurnsBefore(groups).all { it == null })
    }
}

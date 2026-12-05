package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.AppOrigin
import me.rerere.rikkahub.service.MessageQueue
import org.junit.Assert.assertEquals
import org.junit.Test

/** The app's own instructions (scheduled jobs, sub-agents, skill drafts...) stay out of the chat. */
class AppWrittenMessagesTest {

    private val brief = MessageNode(
        messages = listOf(UIMessage.user("[System] Your full text reply to this task is saved...").copy(appOrigin = AppOrigin.SCHEDULED_JOB)),
    )
    private val reply = MessageNode(messages = listOf(UIMessage.assistant("Here is today's brief.")))
    private val typed = MessageNode(messages = listOf(UIMessage.user("thanks, shorter next time")))
    private val answer = MessageNode(messages = listOf(UIMessage.assistant("Will do.")))

    @Test
    fun `an app-written message is not shown, everything a person sent is`() {
        val nodes = listOf(brief, reply, typed, answer)
        assertEquals(listOf(reply, typed, answer), nodes.visibleInChat())
        assertEquals(3, nodes.visibleInChat().groupAutomaticCompactionMessages().size)
    }

    @Test
    fun `jumping to a message counts only the shown rows`() {
        val nodes = listOf(brief, reply, typed, answer)
        assertEquals(1, nodes.compactionGroupIndexOf(typed.id))
        assertEquals(-1, nodes.compactionGroupIndexOf(brief.id))
    }

    @Test
    fun `the tag rides the queue onto the sent message`() {
        val queue = MessageQueue()
        queue.enqueue(listOf(UIMessagePart.Text("job finished, continue")), appOrigin = AppOrigin.TERMUX)
        assertEquals(AppOrigin.TERMUX, queue.takeNext()!!.appOrigin)
    }
}

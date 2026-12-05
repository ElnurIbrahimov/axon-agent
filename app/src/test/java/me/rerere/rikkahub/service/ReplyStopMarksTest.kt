package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

/** A failed reply and one cut short by the app closing are marked, so Continue and Retry show. */
class ReplyStopMarksTest {

    private val q = UIMessage.user("q")

    private fun chat(vararg messages: UIMessage) =
        Conversation.ofId(Uuid.random()).copy(messageNodes = messages.map(MessageNode::of))

    @Test
    fun `a reply that failed partway is marked failed`() {
        val partial = UIMessage.assistant("half")
        val stamped = stampFailedReply(chat(q, partial), setOf(q.id))
        assertEquals("failed", stamped.currentMessages.last().stopReason)
    }

    @Test
    fun `a failure before any reply leaves the last finished reply alone`() {
        val earlier = UIMessage.assistant("an earlier answer")
        val q2 = UIMessage.user("q2")
        val stamped = stampFailedReply(chat(q, earlier, q2), setOf(q.id, earlier.id, q2.id))
        assertNull(stamped.currentMessages.firstOrNull { it.id == earlier.id }?.stopReason)
        val onlyOld = stampFailedReply(chat(q, earlier), setOf(q.id, earlier.id))
        assertNull(onlyOld.currentMessages.last().stopReason)
    }

    @Test
    fun `every member reply still being written in a round is marked, not only the last`() {
        // R3.9: a parallel room writes several replies at once.
        val earlier = UIMessage.assistant("an earlier answer").copy(
            finishedAt = kotlinx.datetime.LocalDateTime(2026, 11, 1, 10, 0),
        )
        val q2 = UIMessage.user("q2")
        val rex = UIMessage.assistant("Rex, half")
        val juno = UIMessage.assistant("Juno, half")
        val done = UIMessage.assistant("Marianne, finished").copy(finishedAt = kotlinx.datetime.LocalDateTime(2026, 11, 1, 10, 5))
        val marked = chat(q, earlier, q2, rex, done, juno).withInterruptedMark().currentMessages.associateBy { it.id }
        assertEquals("interrupted", marked.getValue(rex.id).stopReason)
        assertEquals("interrupted", marked.getValue(juno.id).stopReason)
        assertNull(marked.getValue(done.id).stopReason)
        assertNull(marked.getValue(earlier.id).stopReason)
    }

    @Test
    fun `a reply being written is saved marked as interrupted until it ends`() = runBlocking {
        val id = Uuid.random()
        var live = chat(q, UIMessage.assistant("writing"))
        val written = mutableListOf<Conversation>()
        var generating = true
        val persistence = ChatStreamingPersistence(
            mutexFor = { Mutex() },
            conversationValue = { live },
            generatingSessionIds = { if (generating) setOf(id) else emptySet() },
            persistSnapshot = { _, conversation, _ -> written += conversation; true },
            clock = { 0L },
        )

        persistence.mark(id)
        persistence.persistNow(id)
        assertEquals("interrupted", written.last().currentMessages.last().stopReason)
        assertNull("the live chat is not marked", live.currentMessages.last().stopReason)

        generating = false
        live = chat(q, UIMessage.assistant("written"))
        persistence.mark(id)
        persistence.persistNow(id)
        assertNull(written.last().currentMessages.last().stopReason)
    }
}

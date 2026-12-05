package me.rerere.rikkahub.ui.pages.chat

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R9.7: "Search this chat" restarted its search on every streamed chunk, so while a reply was
 * being written the matches never updated. They now refresh while the reply streams.
 */
class FindWhileStreamingTest {

    @Test
    fun `matches refresh while a reply streams`() = runTest {
        val question = UIMessage.user("tell me about cats").toMessageNode()
        val nodes = MutableStateFlow<List<MessageNode>>(listOf(question))
        val seen = mutableListOf<Pair<Long, Int>>()
        val search = launch { findHitsFlow(nodes, "cat").collect { seen += testScheduler.currentTime to it.size } }

        // A reply streams: a chunk every 50 ms for 3 s, each one more "cat".
        repeat(60) { i ->
            delay(50)
            nodes.value = listOf(question, UIMessage.assistant("cat ".repeat(i + 1)).toMessageNode())
        }
        val streamEnd = testScheduler.currentTime
        advanceTimeBy(1_000)
        search.cancel()

        assertTrue("matches only after the reply: $seen", seen.count { it.first < streamEnd } >= 4)
        assertEquals(61, seen.last().second)
    }
}

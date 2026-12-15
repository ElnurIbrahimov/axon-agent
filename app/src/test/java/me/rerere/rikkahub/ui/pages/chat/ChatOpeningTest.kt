package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.chat.ReadingSpot
import me.rerere.rikkahub.data.db.dao.ConversationReadMarks
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * Opening a chat drew its oldest messages first and then jumped to the end or to the "N new"
 * line: the read marks and the reading spot were read only after the chat showed, and the list
 * was not held until it was placed. Long replies near the place came in empty and then grew,
 * pushing the end off the screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatOpeningTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `the list is placed before it is ever shown`() {
        // The chat page's own pieces: the hold, the placement, and what lets the hold go.
        val state = LazyListState()
        var placed by mutableStateOf(false)
        val seenRows = mutableListOf<Int>()
        compose.setContent {
            LazyColumn(
                state = state,
                modifier = Modifier
                    .height(400.dp)
                    .heldOutOfSight { openingListHeld(hasMessages = true, positioned = placed) },
            ) {
                items(300) { row ->
                    Box(
                        Modifier
                            .height(50.dp)
                            .onPlaced { if (!openingListHeld(hasMessages = true, positioned = placed)) seenRows += row },
                    )
                }
            }
            LaunchedEffect(Unit) {
                placeChatOnOpen(state, target = 200 to 0, bottomIndex = 305, scope = this, capMs = 300, warm = { delay(50) })
                placed = true
            }
        }
        compose.waitUntil(timeoutMillis = 5_000) { placed }
        compose.waitForIdle()

        assertEquals(200, state.firstVisibleItemIndex)
        assertTrue("rows shown before the place: $seenRows", seenRows.isNotEmpty() && seenRows.all { it >= 200 })
    }

    @Test
    fun `the opening waits for the warm-up no longer than its cap`() = runBlocking {
        // A parse cannot be interrupted: with the cap around the parse itself, the chat stayed
        // out of sight until the parse was done.
        val background = CoroutineScope(Dispatchers.Default)
        val started = System.nanoTime()
        val inTime = warmWithin(background, capMs = 100) { withContext(Dispatchers.Default) { Thread.sleep(3_000) } }
        val waitedMs = (System.nanoTime() - started) / 1_000_000
        background.cancel()

        assertFalse(inTime)
        assertTrue("waited $waitedMs ms", waitedMs < 1_500)
        assertTrue("a quick warm-up is waited for", warmWithin(this, capMs = 1_000) { delay(10) })
    }

    private val zone = TimeZone.currentSystemDefault()

    private fun at(minute: Int) = LocalDateTime(2026, 11, 20, 10, minute)

    private fun ms(minute: Int) = at(minute).toInstant(zone).toEpochMilliseconds()

    private fun node(role: MessageRole, minute: Int, text: String = "m$minute") = MessageNode(
        messages = listOf(
            UIMessage(
                role = role,
                parts = listOf(UIMessagePart.Text(text)),
                createdAt = at(minute),
                finishedAt = at(minute),
            ),
        ),
    )

    private val nodes = listOf(
        node(MessageRole.USER, 0),
        node(MessageRole.ASSISTANT, 1),
        node(MessageRole.USER, 2),
        node(MessageRole.ASSISTANT, 3),
        node(MessageRole.USER, 4),
        node(MessageRole.ASSISTANT, 5),
    )

    @Test
    fun `a chat opened for a message opens on it`() {
        assertEquals(3 to 0, openingScrollTarget(nodes, nodes[3].id, unreadSinceMs = null, spot = null))
        assertNull("a message that is gone opens at the bottom", openingScrollTarget(nodes, Uuid.random(), null, null))
    }

    @Test
    fun `replies that came while away open under their line`() {
        assertEquals(3 to 0, openingScrollTarget(nodes, null, unreadSinceMs = ms(2), spot = null))
    }

    @Test
    fun `otherwise it opens where it was left, or at the bottom`() {
        val spot = ReadingSpot(nodeId = nodes[1].id.toString(), offset = 120, atBottom = false)
        assertEquals(1 to 120, openingScrollTarget(nodes, null, unreadSinceMs = null, spot = spot))
        assertNull(openingScrollTarget(nodes, null, null, spot.copy(atBottom = true)))
        assertNull(openingScrollTarget(nodes, null, null, null))
    }

    @Test
    fun `with the question pin on, a send leaves the scroll to the pin`() {
        // The send's own jump to the end, 100 ms in, cut the pin's move short: two jumps per send.
        assertFalse(sendScrollsToEnd(pinOnSend = true, replyRunning = false))
        assertTrue(sendScrollsToEnd(pinOnSend = false, replyRunning = false))
        assertTrue("a message queued behind a running reply still shows where it went", sendScrollsToEnd(pinOnSend = true, replyRunning = true))
    }

    @Test
    fun `the read marks give the new-replies line only when a reply finished after the last read`() {
        assertEquals(50L, unreadSince(ConversationReadMarks(replyDoneAt = 90L, lastReadAt = 50L)))
        assertNull(unreadSince(ConversationReadMarks(replyDoneAt = 40L, lastReadAt = 50L)))
        assertNull(unreadSince(null))
    }

    @Test
    fun `the list is out of sight until a chat with messages is at its place`() {
        assertTrue(openingListHeld(hasMessages = true, positioned = false))
        assertFalse(openingListHeld(hasMessages = true, positioned = true))
        assertFalse("an empty chat shows its greeting at once", openingListHeld(hasMessages = false, positioned = false))
    }

    @Test
    fun `the long replies around the place are parsed first, nearest first`() {
        val long = "word ".repeat(1_000) // 5,000 chars, past the sync limit
        val chat = listOf(
            node(MessageRole.USER, 0, long), // the user's own text is not Markdown-parsed ahead
            node(MessageRole.ASSISTANT, 1, "short"),
            node(MessageRole.ASSISTANT, 2, long + "a"),
            node(MessageRole.USER, 3),
            node(MessageRole.ASSISTANT, 4, long + "b"),
            node(MessageRole.USER, 5),
            node(MessageRole.ASSISTANT, 6, long + "c"),
        ).visibleInChat().groupAutomaticCompactionMessages()

        val shown = repliesToWarm(chat, first = 6, last = 6, radius = 4) { _, text -> text.takeLast(1) }
        assertEquals(listOf("c", "b", "a"), shown)

        val nearBottomOnly = repliesToWarm(chat, first = 6, last = 6, radius = 2) { _, text -> text.takeLast(1) }
        assertEquals(listOf("c", "b"), nearBottomOnly)

        assertEquals("a text already looked at is left out", listOf("c", "a"), repliesToWarm(chat, 6, 6) { _, text -> text.takeLast(1).takeUnless { it == "b" } })
    }
}

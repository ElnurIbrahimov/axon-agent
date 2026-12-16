package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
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
import org.robolectric.annotation.GraphicsMode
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

    /** How many pixels of the chat's frame are drawn in [color]. */
    private fun pixelsIn(color: Color): Int {
        val pixels = compose.onNodeWithTag("chat").captureToImage().toPixelMap()
        var count = 0
        for (x in 0 until pixels.width) for (y in 0 until pixels.height) if (pixels[x, y] == color) count++
        return count
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun `the list is out of sight until it is at its place`() {
        // What is drawn, not the condition: the list is laid out at its top first (the oldest rows,
        // red here) and must draw nothing until it stands at its place (green). The old version of
        // this test read the hold's condition itself, so it passed with the hold off.
        val state = LazyListState()
        var placed by mutableStateOf(false)
        compose.setContent {
            Box(Modifier.size(120.dp, 400.dp).background(Color.White).testTag("chat")) {
                LazyColumn(
                    state = state,
                    modifier = Modifier
                        .fillMaxSize()
                        .heldOutOfSight { openingListHeld(hasMessages = true, positioned = placed) },
                ) {
                    items(300) { row ->
                        Box(Modifier.fillMaxWidth().height(50.dp).background(if (row < 200) Color.Red else Color.Green))
                    }
                }
            }
        }
        compose.waitForIdle()
        assertEquals("held: nothing of the list is drawn", 0, pixelsIn(Color.Red) + pixelsIn(Color.Green))

        compose.runOnIdle {
            runBlocking { placeChatOnOpen(state, target = 200 to 0, bottomIndex = 305, scope = this, capMs = 300, warm = null) }
            placed = true
        }
        compose.waitForIdle()

        assertEquals(200, state.firstVisibleItemIndex)
        assertEquals("no row before the place is ever drawn", 0, pixelsIn(Color.Red))
        assertTrue("the rows at the place are drawn", pixelsIn(Color.Green) > 0)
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

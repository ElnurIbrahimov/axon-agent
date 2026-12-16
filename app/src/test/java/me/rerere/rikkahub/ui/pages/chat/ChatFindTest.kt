package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.ui.components.richtext.AsDrawnCache
import me.rerere.rikkahub.ui.components.richtext.highlightMatches
import me.rerere.rikkahub.utils.stripMarkdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** Find in this chat: every match counted in chat order, arrows wrap, matches drawn highlighted. */
class ChatFindTest {

    private val a = Uuid.random()
    private val b = Uuid.random()

    @Test
    fun `every occurrence is counted in chat order, ignoring case`() {
        val hits = findHits(listOf(a to "Paris is in France. paris!", b to "No match here", a to "PARIS"), "paris")
        assertEquals(3, hits.size)
        assertEquals(listOf(0, 20, 0), hits.map { it.start })
        assertEquals(listOf(a, a, a), hits.map { it.nodeId })
    }

    @Test
    fun `the search counts the words on screen, not the html around them`() {
        // B6 fix round 1: the tags a reply draws as styles are hidden on screen, so "Press Ctrl"
        // matched nothing and "color" matched inside style="color:red".
        val shown = "Press <kbd>Ctrl</kbd> to copy. A <span style=\"color:red\">red</span> word.".stripMarkdown()
        assertEquals(1, findHits(listOf(a to shown), "Press Ctrl").size)
        assertTrue(findHits(listOf(a to shown), "color").isEmpty())
    }

    @Test
    fun `find keeps a finished reply's text read, never one still being written`() {
        // A reply being written changes on every refresh: kept, each refresh pushed the others out.
        fun reply(text: String, finished: Boolean) = MessageNode(
            messages = listOf(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text(text)),
                    finishedAt = if (finished) LocalDateTime(2026, 12, 16, 10, 0) else null,
                ),
            ),
        )
        AsDrawnCache.clear()
        val live = findTexts(listOf(reply("Press <kbd>Ctrl</kbd> while it is being writ", finished = false)))
        assertEquals("Press Ctrl while it is being writ", live.single().second)
        assertEquals(0, AsDrawnCache.size)
        findTexts(listOf(reply("Press <kbd>Ctrl</kbd> to copy.", finished = true)))
        assertEquals(1, AsDrawnCache.size)
    }

    @Test
    fun `a blank search finds nothing`() {
        assertTrue(findHits(listOf(a to "anything"), "   ").isEmpty())
    }

    @Test
    fun `the arrows wrap at both ends`() {
        assertEquals(0, stepFind(current = 2, count = 3, forward = true))
        assertEquals(2, stepFind(current = 0, count = 3, forward = false))
        assertEquals(1, stepFind(current = 0, count = 3, forward = true))
        assertEquals(0, stepFind(current = 0, count = 0, forward = true))
    }

    @Test
    fun `matches are drawn highlighted and the rest of the styling is kept`() {
        val bold = SpanStyle(color = Color.Red)
        val text = buildAnnotatedString {
            withStyle(bold) { append("Paris") }
            append(" and paris")
        }
        val marked = highlightMatches(text, "PARIS", background = Color.Yellow, color = Color.Black)
        assertEquals(text.text, marked.text)
        val highlights = marked.spanStyles.filter { it.item.background == Color.Yellow }
        assertEquals(listOf(0 to 5, 10 to 15), highlights.map { it.start to it.end })
        assertTrue(marked.spanStyles.any { it.item == bold })
    }

    @Test
    fun `text without a match is returned unchanged`() {
        val text = AnnotatedString("nothing to see")
        assertSame(text, highlightMatches(text, "paris", Color.Yellow, Color.Black))
    }
}

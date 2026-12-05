package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The words on a reply's share card: the question it answers as one line, and the answer kept to a card. */
class ShareCardTextTest {

    private fun user(text: String) = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)))
    private fun reply(text: String) = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)))

    @Test
    fun `the question is the nearest message he wrote before the reply`() {
        val first = user("Where does my brother live?")
        val answer = reply("In Baku.")
        val second = user("And  my\nsister?")
        val later = reply("In Ganja.")
        val chat = listOf(first, answer, second, later)
        assertEquals("Where does my brother live?", shareCardQuestion(chat, answer.id))
        assertEquals("And my sister?", shareCardQuestion(chat, later.id))
        assertNull(shareCardQuestion(listOf(answer), answer.id))
        assertNull(shareCardQuestion(chat, reply("not in the chat").id))
    }

    @Test
    fun `a long question is cut at a word with an ellipsis`() {
        val line = shareCardLine("word ".repeat(60), max = 40)
        assertTrue(line.endsWith("…"))
        assertTrue(line.length <= 41)
        assertTrue(!line.removeSuffix("…").endsWith(" "))
        assertEquals("short", shareCardLine("  short  "))
    }

    @Test
    fun `a short answer is kept whole`() {
        assertEquals("Plain answer.", shareCardAnswer(listOf(UIMessagePart.Text("Plain answer."))))
    }

    @Test
    fun `a long answer is cut at a paragraph`() {
        val paragraph = "a".repeat(60)
        val text = List(10) { paragraph }.joinToString("\n\n")
        val card = shareCardAnswer(listOf(UIMessagePart.Text(text)), max = 200)
        assertTrue(card.endsWith("\n\n…"))
        assertTrue(card.removeSuffix("\n\n…").split("\n\n").all { it == paragraph })
    }

    @Test
    fun `a cut inside a code block closes the fence`() {
        val text = "Intro paragraph here.\n\n```kotlin\n" + "val x = 1\n".repeat(40) + "```\n\nAfter."
        val card = shareCardAnswer(listOf(UIMessagePart.Text(text)), max = 120)
        var fences = 0
        var at = card.indexOf("```")
        while (at >= 0) {
            fences++
            at = card.indexOf("```", at + 3)
        }
        assertEquals(0, fences % 2)
        assertTrue(card.endsWith("…"))
    }
}

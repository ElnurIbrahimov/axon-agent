package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.memory.decodeSignals
import me.rerere.rikkahub.data.model.AssistantMemory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** What only one member remembers: picked from its own recall, shown in its turn, recorded on its reply. */
class RoomPrivateRecallTest {

    private fun memory(id: Int, content: String, pinned: Boolean = false) = AssistantMemory(id = id, content = content, pinned = pinned)

    private fun reply(vararg annotations: UIMessageAnnotation) =
        UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Plan for 800.")), annotations = annotations.toList())

    @Test
    fun `a private hit is an own memory that matched, not a pinned row or a stand-in`() {
        val own = listOf(
            memory(1, "Budget for Gabala is 800 AZN"),
            memory(2, "Always answer in English", pinned = true),
            memory(3, "Newest row, matched to nothing"),
            memory(4, "   "),
        )
        val hits = RoomPrivateRecall.hits(own) { id -> id == 3 }
        assertEquals(listOf(1), hits.map { it.id })
    }

    @Test
    fun `a turn shows at most three, one per distinct text, each short`() {
        val hits = listOf(
            memory(1, "Budget for Gabala is 800 AZN"),
            memory(2, "budget for   Gabala is 800 AZN"),
            memory(3, "Hates long drives"),
            memory(4, "Sleeps badly in heat"),
            memory(5, "Has a dog"),
        )
        val shown = RoomPrivateRecall.forCue(hits)
        assertEquals(listOf(1, 3, 4), shown.map { it.id })

        val long = memory(9, "word ".repeat(60) + "\nend")
        val line = RoomPrivateRecall.lines(listOf(long)).single()
        assertTrue(line, line.length <= RoomPrivateRecall.LINE_MAX)
        assertTrue(line, line.endsWith("…") && !line.contains('\n'))
    }

    @Test
    fun `the reply records its private memories, and the count reads them back`() {
        val marked = RoomPrivateRecall.mark(reply(), listOf(7, 3))
        val recall = marked.annotations.filterIsInstance<UIMessageAnnotation.RecalledMemory>().single()
        assertEquals(listOf(7, 3), recall.ids)
        assertEquals(2, recall.count)
        assertEquals(listOf("room_private:3,7"), recall.signals)
        assertEquals(2, privateRecallCount(marked))
        assertEquals(0, privateRecallCount(reply()))
    }

    @Test
    fun `the mark joins the loop's own recall record and survives being applied again`() {
        val loop = UIMessageAnnotation.RecalledMemory(ids = listOf(3, 11), count = 2, signals = listOf("3:KEYWORD:WEAK:", "11:SIMILARITY:STRONG:"))
        val once = RoomPrivateRecall.mark(reply(loop), listOf(3))
        val recall = once.annotations.filterIsInstance<UIMessageAnnotation.RecalledMemory>().single()
        assertEquals(listOf(3, 11), recall.ids)
        assertEquals(listOf("3:KEYWORD:WEAK:", "11:SIMILARITY:STRONG:", "room_private:3"), recall.signals)
        assertSame("idempotent per emission", once, RoomPrivateRecall.mark(once, listOf(3)))
        assertEquals(1, privateRecallCount(once))
        assertSame("nothing private, nothing marked", once, RoomPrivateRecall.mark(once, emptyList()))
    }

    @Test
    fun `recall-signal readers skip the private code`() {
        val codes = listOf("3:KEYWORD:WEAK:", "room_private:3,7")
        assertEquals(listOf(3), decodeSignals(codes).map { it.id })
    }
}

package me.rerere.rikkahub.ui.pages.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA round C - streaming voice: sentence segmentation contract. The splitter must
 * never emit code, never fragment decimals, and must not lose text between deltas.
 */
class TtsSentenceStreamerTest {

    @Test
    fun `latin sentences split on terminator plus whitespace`() {
        val streamer = TtsSentenceStreamer()
        assertEquals(listOf("Hello there."), streamer.feedDelta("Hello there. How are you?"))
        assertEquals(listOf("How are you?"), streamer.finish())
    }

    @Test
    fun `soft terminator at buffer end waits for more text`() {
        val streamer = TtsSentenceStreamer()
        assertEquals(emptyList<String>(), streamer.feedDelta("Alright then."))
        assertEquals(listOf("Alright then."), streamer.feedDelta(" More text."))
        assertEquals(listOf("More text."), streamer.finish())
    }

    @Test
    fun `deltas split mid word are reassembled`() {
        val streamer = TtsSentenceStreamer()
        assertEquals(emptyList<String>(), streamer.feedDelta("Hel"))
        assertEquals(listOf("Hello there."), streamer.feedDelta("lo there. Next "))
    }

    @Test
    fun `short fragments merge into the next sentence`() {
        val streamer = TtsSentenceStreamer()
        assertEquals(
            listOf("Hi. This is long enough already."),
            streamer.feedDelta("Hi. This is long enough already. Next"),
        )
    }

    @Test
    fun `cjk terminators end sentences immediately`() {
        val streamer = TtsSentenceStreamer()
        assertEquals(
            listOf("你好世界啊。", "今天天气不错！"),
            streamer.feedDelta("你好世界啊。今天天气不错！"),
        )
    }

    @Test
    fun `decimals are not fragmented`() {
        val streamer = TtsSentenceStreamer()
        val out = streamer.feedDelta("Pi is 3.14 and more text follows. Done")
        assertEquals(listOf("Pi is 3.14 and more text follows."), out)
    }

    @Test
    fun `closing quote after terminator is a boundary`() {
        val streamer = TtsSentenceStreamer()
        assertEquals(listOf("He said \"stop.\""), streamer.feedDelta("He said \"stop.\" Then left."))
    }

    @Test
    fun `fenced code is dropped`() {
        val streamer = TtsSentenceStreamer()
        val out = streamer.feedDelta("Here is code:\n```kotlin\nval x = 1337\n```\nAll done here ok.")
        out.forEach { assertFalse("spoken text must not contain code", it.contains("val x")) }
        val tail = streamer.finish()
        tail.forEach {
            assertFalse(it.contains("val x"))
            assertFalse(it.contains("```"))
        }
        val everything = out + tail
        assertTrue(everything.any { it.contains("All done here ok") })
    }

    @Test
    fun `a code fence never closes is fully dropped`() {
        val streamer = TtsSentenceStreamer()
        assertEquals(emptyList<String>(), streamer.feedDelta("```\ncode here\n"))
        assertEquals(emptyList<String>(), streamer.finish())
    }

    @Test
    fun `paragraph break ends a sentence`() {
        val streamer = TtsSentenceStreamer()
        assertEquals(listOf("First para talk here."), streamer.feedDelta("First para talk here.\n\nSecond para comes now."))
        assertEquals(listOf("Second para comes now."), streamer.finish())
    }

    @Test
    fun `long unpunctuated text is split at the cap`() {
        val streamer = TtsSentenceStreamer(minChars = 1, maxChars = 400)
        val text = "a".repeat(950)
        val out = streamer.finishAfter(text)
        assertEquals(3, out.size)
        assertTrue(out.all { it.length <= 400 })
        assertEquals(text, out.joinToString(""))
    }

    @Test
    fun `split prefers word boundary near the cap`() {
        val streamer = TtsSentenceStreamer(minChars = 1, maxChars = 20)
        val text = "word ".repeat(10).trim() // 10 words, 54 chars
        val out = streamer.finishAfter(text)
        assertTrue(out.all { it.length <= 20 })
        assertEquals(text, out.joinToString(" "))
    }

    @Test
    fun `reset clears pending state`() {
        val streamer = TtsSentenceStreamer()
        streamer.feedDelta("Partial sentence that is long")
        streamer.reset()
        assertEquals(listOf("Fresh start."), streamer.feedDelta("Fresh start. Done"))
        assertEquals(listOf("Done"), streamer.finish())
    }

    @Test
    fun `inline code is not treated as a fence`() {
        val streamer = TtsSentenceStreamer()
        val out = streamer.feedDelta("Run the `ls` command now please. Then check.")
        assertEquals(listOf("Run the `ls` command now please."), out)
    }

    @Test
    fun `another chat finishing flushes only a turn this chat is no longer streaming`() {
        // A reply streaming here was flushed and reset whenever another chat finished, so the
        // next delta read the whole reply aloud again from its first sentence.
        assertFalse("this chat's reply still streams", flushOnOtherChatDone(streamedThisTurn = true, ownReplyFinished = false))
        assertTrue("he switched away mid-stream: speak the old turn's tail", flushOnOtherChatDone(streamedThisTurn = true, ownReplyFinished = true))
        assertFalse(flushOnOtherChatDone(streamedThisTurn = false, ownReplyFinished = true))
        assertFalse(flushOnOtherChatDone(streamedThisTurn = false, ownReplyFinished = false))
    }

    @Test
    fun `this chat's reply is finished unless its last message is an assistant reply still streaming`() {
        val streaming = me.rerere.ai.ui.UIMessage(role = me.rerere.ai.core.MessageRole.ASSISTANT, parts = emptyList())
        assertFalse(ownReplyFinished(streaming))
        assertTrue(ownReplyFinished(streaming.copy(finishedAt = kotlinx.datetime.LocalDateTime(2026, 12, 1, 10, 0))))
        assertTrue(ownReplyFinished(me.rerere.ai.ui.UIMessage.user("hi")))
        assertTrue("an empty chat", ownReplyFinished(null))
    }
}

/** Helper: feed one big delta, then finish - convenience for the cap tests. */
private fun TtsSentenceStreamer.finishAfter(text: String): List<String> {
    val out = ArrayList<String>()
    out += feedDelta(text)
    out += finish()
    return out
}

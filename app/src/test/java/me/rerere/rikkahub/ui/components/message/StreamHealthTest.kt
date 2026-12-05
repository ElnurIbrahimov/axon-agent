package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import me.rerere.rikkahub.ui.components.message.tools.humanToolName as toolLabel

/** The live line under a reply: first word, current speed, what it waits on. */
class StreamHealthTest {

    private fun reply(vararg parts: UIMessagePart) = UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())

    @Test
    fun `words are counted without splitting`() {
        assertEquals(0, countWords(""))
        assertEquals(3, countWords("  one two\nthree "))
    }

    @Test
    fun `first word is timed from the start and old words don't count`() {
        val meter = StreamHealthMeter()
        meter.start(1_000L)
        meter.sample(1_000L, "r", 40) // a Continue: the reply already held 40 words
        meter.sample(1_500L, "r", 40)
        assertNull(meter.firstWordAfterMs())
        meter.sample(2_200L, "r", 45)
        assertEquals(1_200L, meter.firstWordAfterMs())
    }

    @Test
    fun `a new reply counts from zero, not from the old reply's length`() {
        val meter = StreamHealthMeter()
        meter.start(0L)
        meter.sample(0L, "old", 120) // the previous reply is still last when the turn begins
        meter.sample(500L, "new", 0)
        meter.sample(1_500L, "new", 3)
        assertEquals(1_500L, meter.firstWordAfterMs())
    }

    @Test
    fun `a regenerated version with the same id counts from zero when its text shrinks`() {
        val meter = StreamHealthMeter()
        meter.start(0L)
        meter.sample(0L, "m", 120)
        meter.sample(500L, "m", 0)
        meter.sample(900L, "m", 2)
        assertEquals(900L, meter.firstWordAfterMs())
    }

    @Test
    fun `seconds read as one decimal under ten, whole above`() {
        assertEquals("1.2 s", seconds(1_250L))
        assertEquals("0.4 s", seconds(400L))
        assertEquals("12 s", seconds(12_900L))
    }

    @Test
    fun `speed is over the last few seconds and blank while paused`() {
        val meter = StreamHealthMeter(windowMs = 3_000L)
        meter.start(0L)
        meter.sample(0L, "r", 0)
        meter.sample(1_000L, "r", 20)
        meter.sample(2_000L, "r", 40)
        assertEquals(20.0, meter.wordsPerSecond()!!, 0.01)
        // A tool runs: no new words for 4 s, the window slides past the writing.
        meter.sample(4_000L, "r", 40)
        meter.sample(6_000L, "r", 40)
        assertNull(meter.wordsPerSecond())
    }

    @Test
    fun `an unfinished tool is what the reply waits on`() {
        val running = UIMessagePart.Tool(toolCallId = "a", toolName = "search_web", input = "{}", executionStartedAt = 10_000L)
        val queued = UIMessagePart.Tool(toolCallId = "b", toolName = "web_fetch", input = "{}")
        val done = UIMessagePart.Tool(toolCallId = "c", toolName = "tap", input = "{}", output = listOf(UIMessagePart.Text("ok")))
        val meter = StreamHealthMeter().apply { start(0L) }
        val health = readStreamHealth(meter, reply(done, UIMessagePart.Text("Looking"), running, queued), nowMs = 16_000L, otherModel = null)
        assertEquals(toolLabel("search_web"), health.waitingOn)
        assertEquals(1, health.alsoRunning)
        assertEquals(6_000L, health.waitingMs)
        assertEquals(2, unfinishedTools(reply(running, queued, done)).size)
        assertTrue(unfinishedTools(UIMessage(role = MessageRole.USER, parts = listOf(running))).isEmpty())
    }
}
